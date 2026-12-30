package app.daiyu.android

/** Local, inert Markdown syntax tree. No HTML, image loading, URI handling or Android APIs. */
internal sealed interface MarkdownBlock {
    data class Paragraph(val content: List<MarkdownInline>, val video: GeneratedVideoSource? = null) : MarkdownBlock
    data class Heading(val level: Int, val content: List<MarkdownInline>) : MarkdownBlock
    data class Code(val text: String, val language: String = "", val closed: Boolean = true, val exportText: String? = null, val windowEnd: Boolean = true) : MarkdownBlock
    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock
    data class Items(val ordered: Boolean, val start: Int, val items: List<Item>) : MarkdownBlock
    data class Item(val blocks: List<MarkdownBlock>, val checked: Boolean? = null, val showMarker: Boolean = true)
    data class Table(val header: List<List<MarkdownInline>>, val rows: List<List<List<MarkdownInline>>>,
        val alignment: List<Alignment>, val headerVisible: Boolean = true,
        val widthHeader: List<List<MarkdownInline>>? = null) : MarkdownBlock
    data object Rule : MarkdownBlock
    enum class Alignment { LEFT, CENTER, RIGHT }
}

internal sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline
    data class Code(val text: String) : MarkdownInline
    data class Emphasis(val content: List<MarkdownInline>, val bold: Boolean, val italic: Boolean) : MarkdownInline
    data class Strike(val content: List<MarkdownInline>) : MarkdownInline
    data class Link(val content: List<MarkdownInline>, val destination: String) : MarkdownInline
    data object Break : MarkdownInline
}

/**
 * Common chat Markdown, deliberately not an HTML/CommonMark browser. Limits bound recursive nesting,
 * not message length; excess nesting stays readable literal text. Fences are consumed before any
 * other block syntax. Inline code is tokenized before delimiters and links can never cross it.
 */
internal object MarkdownParser {
    private val fence = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    private val heading = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*)|$)")
    private val setext = Regex("^ {0,3}(=+|-+)[ \\t]*$")
    private val quote = Regex("^ {0,3}>[ \\t]?(.*)$")
    private val marker = Regex("^( {0,3})([-+*]|[0-9]{1,9}[.)])([ \\t]+)(.*)$")
    private val task = Regex("^\\[([ xX])]([ \\t]+|$)(.*)$")
    private val separator = Regex("^:?-+:?$")
    private const val MAX_DEPTH = 24
    // Bound synthetic padding and the eventual renderer node count, not explicit input length.
    internal const val MAX_TABLE_CELLS = 16_384L
    internal const val MAX_TABLE_PADDING = 4_096L

    private class ParseCheck(private val checkCancelled: (() -> Unit)?, val streaming: Boolean = false,
        val trace: MarkdownSourceTrace? = null,
    ) {
        fun slice(text: String, start: Int, end: Int = text.length): String = trace?.slice(text, start, end) ?: text.substring(start, end)
        fun trim(text: String): String = trace?.trim(text) ?: text.trim()
        fun join(lines: List<String>): String = trace?.join(lines) ?: lines.joinToString("\n")
        var openRootFence: String? = null
        var restartLine = 0
        var restartBlocks = 0
        private var remaining = 1024
        fun now() { checkCancelled?.invoke() }
        fun step() {
            if (checkCancelled != null && --remaining == 0) {
                remaining = 1024
                checkCancelled.invoke()
            }
        }
    }

    fun parse(source: String): List<MarkdownBlock> = parseChecked(source, ParseCheck(null))

    fun parse(source: String, checkCancelled: () -> Unit): List<MarkdownBlock> =
        parseChecked(source, ParseCheck(checkCancelled))

    fun parseStreaming(source: String): List<MarkdownBlock> = parseChecked(source, ParseCheck(null, streaming = true))

    fun parseStreaming(source: String, checkCancelled: () -> Unit): List<MarkdownBlock> =
        parseChecked(source, ParseCheck(checkCancelled, streaming = true))

    // This is a parser checkpoint, not a search for blank lines in raw Markdown.
    // Only the root loop can certify the end of a fence, list, table or quote.
    // No source, AST or chain of preceding documents is retained in the mark.
    internal class RootMark(val start: Int, val blocks: Int)

    internal fun streamingSuffix(source: String, prefix: List<MarkdownBlock>?, mark: RootMark?,
        checkCancelled: () -> Unit,
    ): Pair<List<MarkdownBlock>, RootMark?> {
        checkCancelled()
        val cut = mark?.takeIf { prefix != null && it.blocks in 1..prefix.size && it.start in 1 until source.length }
        val start = cut?.start ?: 0
        val keep = cut?.blocks ?: 0
        // A normalized CRLF document would need a separate raw offset map.
        if (source.indexOf('\r', start) >= 0) return parseStreaming(source, checkCancelled) to null
        val lines = source.substring(start).split('\n')
        val state = ParseCheck(checkCancelled, streaming = true)
        val next = blocks(lines, 0, state)
        var restart = cut
        if (state.restartBlocks > 0) {
            var at = start
            for (i in 0 until state.restartLine) { state.step(); at += lines[i].length + 1 }
            restart = RootMark(at, keep + state.restartBlocks)
        }
        val result = if (keep == 0) next else ArrayList<MarkdownBlock>(keep + next.size).apply {
            addAll(checkNotNull(prefix).subList(0, keep))
            addAll(next)
        }
        checkCancelled()
        return result to restart
    }

    fun parseDocument(source: String, streaming: Boolean = false, checkCancelled: (() -> Unit)? = null): MarkdownSourceDocument {
        val trace = MarkdownSourceTrace(source)
        val cancel = ParseCheck(checkCancelled, streaming, trace)
        return trace.document(parseChecked(source, cancel))
    }

    /** Keep a generated section outside an unfinished top-level fence without changing its body. */
    fun appendStandaloneSection(source: String, section: String): String {
        val state = ParseCheck(null)
        parseChecked(source, state)
        return source + state.openRootFence?.let { "\n$it" }.orEmpty() + "\n\n" + section
    }

    private fun openingFence(line: String): MatchResult? = fence.matchEntire(line)?.takeUnless {
        it.groupValues[1][0] == '`' && it.groupValues[2].contains('`')
    }

    private fun closesFence(line: String, delimiter: String): Boolean {
        val closing = line.trimStart(' ')
        return line.length - closing.length <= 3 &&
            closing.takeWhile { it == delimiter[0] }.length >= delimiter.length &&
            closing.dropWhile { it == delimiter[0] }.isBlank()
    }

    private fun containerFence(current: String?, line: String): String? =
        if (current != null) current.takeUnless { closesFence(line, current) }
        else openingFence(line)?.groupValues?.get(1)

    private fun parseChecked(source: String, cancel: ParseCheck): List<MarkdownBlock> {
        cancel.now()
        val result = blocks(cancel.trace?.lines() ?: source.replace("\r\n", "\n").replace('\r', '\n').split('\n'), 0, cancel)
        cancel.now()
        return result
    }

    private fun stripAtxClosingHashes(text: String, cancel: ParseCheck): String {
        fun horizontal(c: Char) = c == ' ' || c == '\t'
        var end = text.length
        while (end > 0 && horizontal(text[end - 1])) { cancel.step(); end-- }
        val hashEnd = end
        while (end > 0 && text[end - 1] == '#') { cancel.step(); end-- }
        if (end == hashEnd || end == 0 || !horizontal(text[end - 1])) return text
        while (end > 0 && horizontal(text[end - 1])) { cancel.step(); end-- }
        return cancel.slice(text, 0, end)
    }

    private fun indentedCodePrefix(line: String, cancel: ParseCheck): Int? {
        var column = 0
        for (index in line.indices) {
            cancel.step()
            column = when (line[index]) {
                ' ' -> column + 1
                '\t' -> (column / 4 + 1) * 4
                else -> return null
            }
            if (column >= 4) return index + 1
        }
        return null
    }

    private fun isRule(line: String, cancel: ParseCheck): Boolean {
        var indent = 0
        while (indent < line.length && line[indent] == ' ') {
            cancel.step()
            if (++indent > 3) return false
        }
        if (line.getOrNull(indent) == '\t') return false
        var start = 0
        var end = line.length
        while (start < end && line[start].isWhitespace()) { cancel.step(); start++ }
        while (end > start && line[end - 1].isWhitespace()) { cancel.step(); end-- }
        if (start == end || line[start] !in "*-_") return false
        val marker = line[start]
        var count = 0
        for (index in start until end) {
            cancel.step()
            val c = line[index]
            if (c == ' ' || c == '\t') continue
            if (c != marker) return false
            count++
        }
        return count >= 3
    }

    private fun blocks(lines: List<String>, depth: Int, cancel: ParseCheck,
        pendingTail: Boolean = cancel.streaming, tailLineTerminated: Boolean = false,
    ): List<MarkdownBlock> {
        if (depth >= MAX_DEPTH) return listOf(MarkdownBlock.Paragraph(listOf(mappedText(cancel.join(lines), cancel))))
        val result = mutableListOf<MarkdownBlock>()
        var i = 0
        fun startsBlock(at: Int): Boolean {
            val s = lines[at]
            return s.isBlank() || fence.matches(s) || heading.matches(s) || quote.matches(s) ||
                marker.matches(s) || isRule(s, cancel) || indentedCodePrefix(s, cancel) != null
        }
        fun pendingAt(at: Int): Boolean = pendingTail &&
            (at == lines.size || (at == lines.lastIndex && lines[at].isEmpty()))
        while (i < lines.size) {
            cancel.step()
            val line = lines[i]
            if (line.isBlank()) { i++; continue }
            // A temporary EOF dash can still become the next list item, not a Setext heading.
            if (pendingTail && !tailLineTerminated && i == lines.lastIndex && setext.matches(line)) break
            // A real, terminated next root after a blank separator fixes the previous
            // block's EOF lookahead, including a possible Setext or table delimiter.
            // Never checkpoint at a temporary final newline or inside a container.
            if (depth == 0 && pendingTail && result.isNotEmpty() && i in 1 until lines.lastIndex &&
                lines[i - 1].isEmpty() && !line.first().isWhitespace()) {
                cancel.restartLine = i
                cancel.restartBlocks = result.size
            }
            if (depth == 0) cancel.trace?.rootBlock(result.size, line)
            val opening = openingFence(line)
            if (opening != null) {
                val delimiter = opening.groupValues[1]
                val openingIndent = line.takeWhile { it == ' ' }.length
                val body = mutableListOf<String>()
                var closed = false
                var bodyTerminated = false
                i++
                while (i < lines.size) {
                    cancel.step()
                    val closing = lines[i].trimStart(' ')
                    if (closesFence(lines[i], delimiter)) { closed = true; i++; break }
                    if (pendingTail && !tailLineTerminated && i == lines.lastIndex && closing.isNotEmpty() &&
                        lines[i].length - closing.length <= 3 && closing.all { it == delimiter[0] } && closing.length < delimiter.length) {
                        i++; continue
                    }
                    body += cancel.slice(lines[i], minOf(openingIndent, lines[i].takeWhile { it == ' ' }.length))
                    bodyTerminated = i < lines.lastIndex
                    i++
                }
                if (depth == 0 && !closed) cancel.openRootFence = delimiter
                val code = cancel.join(if (bodyTerminated && body.isNotEmpty()) body + cancel.slice(body.last(), body.last().length) else body)
                result += mappedCode(code, opening.groupValues[2].trim().substringBefore(' '), closed, cancel)
                continue
            }
            val title = heading.matchEntire(line)
            if (title != null) {
                val text = stripAtxClosingHashes(cancel.slice(line, title.groups[2]?.range?.first ?: line.length), cancel)
                result += MarkdownBlock.Heading(title.groupValues[1].length, inline(text, cancel, pendingTail && !tailLineTerminated && i == lines.lastIndex)); i++; continue
            }
            if (isRule(line, cancel)) { cancel.trace?.rule(line); result += MarkdownBlock.Rule; i++; continue }
            if (quote.matches(line)) {
                val inner = mutableListOf<String>()
                var currentFence: String? = null
                while (i < lines.size) {
                    cancel.step()
                    val match = quote.matchEntire(lines[i])
                    if (match != null) {
                        inner += cancel.slice(lines[i], match.groups[1]!!.range.first)
                        currentFence = containerFence(currentFence, match.groupValues[1])
                        i++; continue
                    }
                    // Common lazy continuation of a quoted paragraph, but not after a blank,
                    // heading, nested container or code opener.
                    val previous = inner.lastOrNull()
                    if (currentFence == null && !startsBlock(i) && previous != null && previous.isNotBlank() &&
                        !heading.matches(previous) && !setext.matches(previous) && indentedCodePrefix(previous, cancel) == null &&
                        !quote.matches(previous) && !marker.matches(previous) &&
                        !fence.matches(previous) && !isRule(previous, cancel)) {
                        inner += lines[i]; i++; continue
                    }
                    break
                }
                result += MarkdownBlock.Quote(blocks(inner, depth + 1, cancel, pendingAt(i),
                    tailLineTerminated || i < lines.size)); continue
            }
            val firstMarker = marker.matchEntire(line)
            if (firstMarker != null) {
                val ordered = firstMarker.groupValues[2].first().isDigit()
                val bullet = firstMarker.groupValues[2].last()
                val items = mutableListOf<MarkdownBlock.Item>()
                while (i < lines.size) {
                    cancel.step()
                    if (isRule(lines[i], cancel)) break
                    val m = marker.matchEntire(lines[i]) ?: break
                    if (m.groupValues[2].first().isDigit() != ordered || m.groupValues[2].last() != bullet) break
                    val indent = m.groupValues[1].length
                    val contentIndent = indent + m.groupValues[2].length + m.groupValues[3].length
                    val itemLine = lines[i]
                    val itemText = cancel.slice(itemLine, m.groups[4]!!.range.first)
                    val check = task.matchEntire(itemText)
                    val inner = mutableListOf(if (check == null) itemText else cancel.slice(itemText, check.groups[3]!!.range.first))
                    var currentFence = containerFence(null, inner.first())
                    i++
                    while (i < lines.size) {
                        cancel.step()
                        val next = lines[i]
                        if (next.isBlank()) {
                            // Keep loose-list blocks, but do not swallow a following outside paragraph.
                            var after = i + 1
                            while (after < lines.size && lines[after].isBlank()) { cancel.step(); after++ }
                            if (after >= lines.size || lines[after].takeWhile { it == ' ' }.length < contentIndent) break
                            repeat(after - i) { offset -> cancel.step(); inner += cancel.slice(lines[i + offset], lines[i + offset].length) }; i = after; continue
                        }
                        val spaces = next.takeWhile { it == ' ' }.length
                        if (spaces >= contentIndent || next.startsWith('\t')) {
                            val content = cancel.slice(next, if (next.startsWith('\t')) 1 else contentIndent)
                            inner += content; currentFence = containerFence(currentFence, content)
                            i++; continue
                        }
                        val previous = inner.lastOrNull()
                        if (currentFence != null || marker.matches(next) || startsBlock(i) || previous == null || previous.isBlank() ||
                            heading.matches(previous) || setext.matches(previous) || fence.matches(previous) || quote.matches(previous) ||
                            isRule(previous, cancel) || indentedCodePrefix(previous, cancel) != null) break
                        inner += next; i++ // ordinary lazy paragraph continuation
                    }
                    val item = MarkdownBlock.Item(blocks(inner, depth + 1, cancel, pendingAt(i),
                        tailLineTerminated || i < lines.size), check?.let { it.groupValues[1] != " " })
                    cancel.trace?.let { it.record(item, intArrayOf(it.at(itemLine, m.groups[2]!!.range.last))) }
                    items += item
                    while (i < lines.size && lines[i].isBlank()) { cancel.step(); i++ }
                }
                result += MarkdownBlock.Items(ordered,
                    if (ordered) firstMarker.groupValues[2].dropLast(1).toIntOrNull() ?: 1 else 1, items)
                continue
            }
            if (indentedCodePrefix(line, cancel) != null) {
                val code = mutableListOf<String>()
                while (i < lines.size && (indentedCodePrefix(lines[i], cancel) != null || lines[i].isBlank())) {
                    cancel.step()
                    code += cancel.slice(lines[i], indentedCodePrefix(lines[i], cancel) ?: lines[i].length); i++
                }
                result += mappedCode(cancel.join(code.dropLastWhile { it.isBlank() }), cancel = cancel); continue
            }
            // A GFM delimiter row needs the same number of cells as its header.
            val cells = splitCells(line, cancel, pendingTail && i == lines.lastIndex && !tailLineTerminated)
            val separators = if (cells == null) null else lines.getOrNull(i + 1)?.let { splitCells(it, cancel) }
            if (pendingTail && !tailLineTerminated && cells != null &&
                (i == lines.lastIndex || (i + 1 == lines.lastIndex &&
                    lines[i + 1].all { it in "|-: \t" }))) break
            if (cells != null && separators != null && cells.size == separators.size &&
                separators.all { cancel.step(); separator.matches(it.trim()) }) {
                val tableStart = i
                i += 2
                val rawRows = mutableListOf<Pair<List<String>, Int?>>()
                var totalCells = cells.size.toLong() // include the header in the node budget
                var padding = 0L
                var overBudget = totalCells > MAX_TABLE_CELLS
                while (i < lines.size && lines[i].isNotBlank() && !startsBlock(i)) {
                    cancel.step()
                    var pendingCell: Int? = null
                    val row = splitCells(lines[i], cancel, pendingTail && !tailLineTerminated && i == lines.lastIndex) {
                        pendingCell = it
                    } ?: break
                    if (!overBudget) {
                        // Long arithmetic and early saturation: no width * height Int overflow,
                        // and no padding/inline ASTs until the entire table has passed preflight.
                        totalCells += cells.size.toLong()
                        padding += maxOf(0, cells.size - row.size).toLong()
                        overBudget = totalCells > MAX_TABLE_CELLS || padding > MAX_TABLE_PADDING
                        if (overBudget) rawRows.clear() else rawRows += row to pendingCell
                    }
                    i++
                }
                if (overBudget) {
                    // One wrapping, inert text block: retain delimiter, extra columns and every
                    // explicit row verbatim without synthesizing millions of empty cells/nodes.
                    result += mappedCode(cancel.join(lines.subList(tableStart, i)), cancel = cancel)
                    continue
                }
                val align = separators.map { cancel.step(); when {
                    it.trim().startsWith(':') && it.trim().endsWith(':') -> MarkdownBlock.Alignment.CENTER
                    it.trim().endsWith(':') -> MarkdownBlock.Alignment.RIGHT
                    else -> MarkdownBlock.Alignment.LEFT
                } }
                val rows = rawRows.map { (row, pendingCell) -> cells.indices.map { column ->
                    cancel.step()
                    cell(row.getOrElse(column) { cancel.slice(line, line.length) }, cancel, column == pendingCell)
                } }
                result += MarkdownBlock.Table(cells.map { cancel.step(); cell(it, cancel) }, rows, align); continue
            }
            val paragraph = mutableListOf(line)
            i++
            var level: Int? = null
            while (i < lines.size && lines[i].isNotBlank()) {
                cancel.step()
                if (setext.matches(lines[i])) {
                    if (pendingTail && !tailLineTerminated && i == lines.lastIndex) break
                    level = if (lines[i].trim().startsWith('=')) 1 else 2; i++; break
                }
                if (startsBlock(i)) break
                paragraph += lines[i]; i++
            }
            val source = cancel.join(paragraph)
            val video = if (depth == 0 && level == null) GeneratedVideoLink.parse(source) else null
            if (video != null) {
                // One atomic video card at the closing tag, even when a history window splits the source.
                val label = "生成的视频"
                val origins = cancel.trace?.let { trace ->
                    val end = trace.at(source, source.lastIndexOf('>'))
                    IntArray(label.length) { end }
                }
                result += MarkdownBlock.Paragraph(listOf(mappedText(label, cancel, origins)), GeneratedVideoSource(video))
                continue
            }
            val content = inline(source, cancel, level == null && (pendingAt(i) || (pendingTail && !tailLineTerminated && i == lines.lastIndex && setext.matches(lines[i]))))
            result += level?.let { MarkdownBlock.Heading(it, content) } ?: MarkdownBlock.Paragraph(content)
        }
        return result
    }

    /** Escaped pipes and pipes in matching code spans are cell content, not separators. */
    internal fun splitCells(line: String): List<String>? = splitCells(line, ParseCheck(null))

    private fun splitCells(line: String, cancel: ParseCheck, pendingTail: Boolean = false,
        pendingCell: (Int) -> Unit = {},
    ): List<String>? {
        if ('|' !in line) return null
        val cells = mutableListOf<String>()
        var start = 0
        var i = 0
        var firstPipe = -1
        var lastPipe = -1
        val codeEnds = codeEnds(line, cancel)
        while (i < line.length) {
            cancel.step()
            when (line[i]) {
                '\\' -> { i += 2; continue }
                '`' -> {
                    var runEnd = i
                    while (runEnd < line.length && line[runEnd] == '`') { cancel.step(); runEnd++ }
                    val end = codeEnds[i]
                    if (end != null) { i = end.second; continue }
                    if (pendingTail) break
                    i = runEnd; continue
                }
                '|' -> {
                    cells += cancel.trim(cancel.slice(line, start, i)); start = i + 1
                    if (firstPipe < 0) firstPipe = i
                    lastPipe = i
                }
            }
            i++
        }
        if (firstPipe < 0) return null
        cells += cancel.trim(cancel.slice(line, start))
        if (line.substring(0, firstPipe).isBlank()) cells.removeAt(0)
        val terminated = line.substring(lastPipe + 1).isBlank()
        if (terminated) cells.removeAt(cells.lastIndex)
        if (pendingTail && !terminated && cells.isNotEmpty()) pendingCell(cells.lastIndex)
        return cells.takeIf { it.isNotEmpty() }
    }

    /** Index equal-length backtick runs once, including unmatched runs in streaming input. */
    private fun codeEnds(s: String, cancel: ParseCheck): Map<Int, Pair<Int, Int>> {
        if ('`' !in s) return emptyMap()
        val runs = mutableListOf<Pair<Int, Int>>()
        var cursor = 0
        while (cursor < s.length) {
            cancel.step()
            val start = s.indexOf('`', cursor)
            if (start < 0) break
            var end = start + 1
            while (end < s.length && s[end] == '`') { cancel.step(); end++ }
            runs += start to end; cursor = end
        }
        val nextByLength = mutableMapOf<Int, Int>()
        val ends = mutableMapOf<Int, Pair<Int, Int>>()
        runs.asReversed().forEach { (start, end) ->
            cancel.step()
            nextByLength[end - start]?.let { ends[start] = end to it }
            var before = start - 1
            while (before >= 0 && s[before] == '\\') { cancel.step(); before-- }
            if ((start - before - 1) % 2 == 1 && end - start > 1) {
                // An escaped first backtick leaves a shorter possible opening run.
                nextByLength[end - start - 1]?.let { ends[start + 1] = end to it }
            }
            nextByLength[end - start] = end
        }
        return ends
    }

    private data class Token(val node: MarkdownInline? = null, val delimiter: Char = ' ',
        val count: Int = 0, val open: Boolean = false, val close: Boolean = false, val pendingOpen: Boolean = false,
        val origins: IntArray? = null)

    /** Deterministic work counter for destination scans/copies, including failed candidates. */
    internal class LinkWork(sourceLength: Int) {
        val limit: Long = sourceLength.toLong() * 8 + 64
        var operations: Long = 0
            private set
        var exhausted: Boolean = false
            private set

        fun spend(units: Long = 1): Boolean {
            if (units > limit - operations) { exhausted = true; return false }
            operations += units
            return true
        }
    }

    fun inline(source: String): List<MarkdownInline> = inline(source, LinkWork(source.length))

    fun inline(source: String, checkCancelled: () -> Unit): List<MarkdownInline> =
        inlineChecked(source, LinkWork(source.length), ParseCheck(checkCancelled))

    internal fun inline(source: String, work: LinkWork): List<MarkdownInline> =
        inlineChecked(source, work, ParseCheck(null))

    private fun inlineChecked(source: String, work: LinkWork, cancel: ParseCheck): List<MarkdownInline> {
        cancel.now()
        val result = inline(source, 0, true, work, cancel)
        cancel.now()
        return result
    }

    private fun mappedText(text: String, cancel: ParseCheck, origins: IntArray? = null): MarkdownInline.Text =
        MarkdownInline.Text(text).also { node -> cancel.trace?.let { it.record(node, origins ?: it.positions(text)) } }

    private fun mappedCode(text: String, language: String = "", closed: Boolean = true, cancel: ParseCheck): MarkdownBlock.Code =
        MarkdownBlock.Code(text, language, closed).also { node -> cancel.trace?.let { it.record(node, it.positions(text)) } }

    private fun literalToken(token: Token, cancel: ParseCheck, count: Int = token.count): MarkdownInline.Text =
        mappedText(token.delimiter.toString().repeat(count), cancel, token.origins?.take(count)?.toIntArray())

    private fun inline(source: String, cancel: ParseCheck, pendingTail: Boolean = false): List<MarkdownInline> =
        inline(source, 0, true, LinkWork(source.length), cancel, pendingTail)

    // Only table cells consult the whole inline list for source ownership.
    // Paragraphs and headings already carry exact origins on their leaves.
    private fun cell(source: String, cancel: ParseCheck, pendingTail: Boolean = false): List<MarkdownInline> =
        inline(source, cancel, pendingTail).also { cancel.trace?.recordList(it, source) }

    // Stop before every character handled specially by the tokenizer below. Keep cancellation
    // cooperative even when the whole input is a single unformatted run.
    private fun literalEnd(source: String, start: Int, cancel: ParseCheck): Int {
        var end = start
        while (end < source.length) {
            cancel.step()
            when (source[end]) {
                '\\', '\n', '`', '[', '<', '*', '_', '~', '&' -> break
                else -> end++
            }
        }
        return end
    }

    private fun inline(input: String, depth: Int, allowLinks: Boolean, work: LinkWork,
        cancel: ParseCheck, pendingTail: Boolean = false,
    ): List<MarkdownInline> {
        val hasLabelCandidate = allowLinks && '[' in input
        val source = if (pendingTail && hasLabelCandidate) pendingLinkStart(input, cancel)?.let { cancel.slice(input, 0, it) } ?: input else input
        if (depth >= MAX_DEPTH) return listOf(mappedText(source, cancel))
        val prefix = literalEnd(source, 0, cancel)
        if (prefix > 0 && prefix == source.length) return listOf(mappedText(source, cancel))
        val tokens = mutableListOf<Token>()
        val plain = StringBuilder()
        val plainOrigins = cancel.trace?.let { InlineOriginBuffer() }
        fun append(start: Int, end: Int = start + 1) {
            plain.append(source, start, end)
            if (plainOrigins != null) for (at in start until end) {
                cancel.step()
                plainOrigins += cancel.trace!!.at(source, at)
            }
        }
        fun replacement(value: String, consumedEnd: Int) {
            plain.append(value)
            if (plainOrigins != null) repeat(value.length) { plainOrigins += cancel.trace!!.at(source, consumedEnd - 1) }
        }
        fun flush() {
            if (plain.isNotEmpty()) {
                val node = MarkdownInline.Text(plain.toString())
                plainOrigins?.let { cancel.trace!!.record(node, it.drain()) }
                tokens += Token(node)
                plain.clear()
            }
        }
        fun lineBreak(at: Int): MarkdownInline {
            cancel.trace?.lineBreak(source, at)
            return MarkdownInline.Break
        }
        // Bracket pairs are indexed once, avoiding quadratic scans of long unclosed input.
        val bracketEnds = mutableMapOf<Int, Int>()
        val stack = ArrayDeque<Int>()
        val destinations = mutableMapOf<Int, Pair<String, Int>>()
        var p = if (hasLabelCandidate) prefix else source.length
        val codeEnds = codeEnds(source, cancel)
        while (p < source.length) {
            cancel.step()
            if (source[p] == '\\') { p += 2; continue }
            if (source[p] == '`') {
                var runEnd = p
                while (runEnd < source.length && source[runEnd] == '`') { cancel.step(); runEnd++ }
                val end = codeEnds[p]
                if (end != null) { p = end.second; continue }
                if (pendingTail) break
                p = runEnd; continue
            }
            if (source[p] == '[') stack.addLast(p)
            if (source[p] == ']' && stack.isNotEmpty()) {
                val open = stack.removeLast()
                bracketEnds[open] = p
                if (allowLinks && !imagePrefix(source, open) && source.getOrNull(p + 1) == '(') {
                    val destination = linkDestination(source, p + 1, work, cancel)
                    if (work.exhausted) return listOf(mappedText(source, cancel))
                    if (destination != null) {
                        destinations[open] = destination
                        p = destination.second
                        continue
                    }
                }
            }
            p++
        }
        var i = prefix
        if (prefix > 0) append(0, prefix)
        var noMoreAngles = false
        while (i < source.length) {
            cancel.step()
            val c = source[i]
            if (c == '\\' && i + 1 < source.length && source[i + 1] in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~") {
                append(i + 1); i += 2; continue
            }
            if (c == '\\' && source.getOrNull(i + 1) == '\n') {
                flush(); tokens += Token(lineBreak(i + 1)); i += 2; continue
            }
            if (c == '\n' && plain.endsWith("  ")) {
                while (plain.endsWith(" ")) { cancel.step(); plain.setLength(plain.length - 1); plainOrigins?.removeLast() }
                flush(); tokens += Token(lineBreak(i)); i++; continue
            }
            if (c == '`') {
                var runEnd = i
                while (runEnd < source.length && source[runEnd] == '`') { cancel.step(); runEnd++ }
                val run = runEnd - i
                val end = codeEnds[i]
                if (end != null) {
                    flush()
                    var mapped = cancel.slice(source, end.first, end.second - run)
                    var text = mapped.replace('\n', ' ')
                    if (text.startsWith(' ') && text.endsWith(' ') && text.any { it != ' ' }) {
                        mapped = cancel.slice(mapped, 1, mapped.length - 1); text = text.substring(1, text.length - 1)
                    }
                    val node = MarkdownInline.Code(text)
                    cancel.trace?.let { it.record(node, it.positions(mapped)) }
                    tokens += Token(node); i = end.second; continue
                }
                if (pendingTail) {
                    flush()
                    val mapped = cancel.slice(source, runEnd)
                    val text = mapped.replace('\n', ' ')
                    if (text.isNotEmpty()) {
                        val node = MarkdownInline.Code(text)
                        cancel.trace?.let { it.record(node, it.positions(mapped)) }
                        tokens += Token(node)
                    }
                    i = source.length; continue
                }
                append(i, runEnd); i = runEnd; continue
            }
            if (allowLinks && c == '[' && !imagePrefix(source, i)) {
                val close = bracketEnds[i]
                val destination = destinations[i]
                // Discard partial formatting too: exhaustion must preserve the exact original,
                // not reinterpret its tail (entities, escapes or emphasis) as fresh syntax.
                if (work.exhausted) return listOf(mappedText(source, cancel))
                if (close != null && destination != null) {
                    if (MarkdownText.isSafeLink(destination.first)) {
                        flush(); tokens += Token(MarkdownInline.Link(
                            inline(cancel.slice(source, i + 1, close), depth + 1, false, work, cancel), destination.first))
                    } else append(i, destination.second) // rejected links stay literal
                    i = destination.second; continue
                }
            }
            if (c == '<' && !noMoreAngles) {
                val end = source.indexOf('>', i + 1)
                if (end < 0) noMoreAngles = true
                if (end > i) {
                    val url = source.substring(i + 1, end)
                    if (allowLinks && MarkdownText.isSafeLink(url)) {
                        flush(); tokens += Token(MarkdownInline.Link(listOf(mappedText(cancel.slice(source, i + 1, end), cancel)), url)); i = end + 1; continue
                    }
                    // HTML remains visible and inert, including its attributes.
                    append(i, end + 1); i = end + 1; continue
                }
            }
            if (c in "*_~") {
                var end = i + 1
                while (end < source.length && source[end] == c) { cancel.step(); end++ }
                val count = end - i
                if ((c != '~' && count <= MAX_DEPTH * 2) || (c == '~' && count == 2)) {
                    val before = if (i > 0) source.codePointBefore(i) else null
                    val after = if (end < source.length) source.codePointAt(end) else null
                    val beforeSpace = before == null || Character.isWhitespace(before)
                    val afterSpace = after == null || Character.isWhitespace(after)
                    val beforePunctuation = before?.isMarkdownPunctuation() == true
                    val afterPunctuation = after?.isMarkdownPunctuation() == true
                    // CJK prose does not require spaces around quoted or punctuated emphasis.
                    val cjkOpening = c == '*' && before?.isCjkLetter() == true && afterPunctuation
                    // A bold label can be immediately followed by a number, e.g. **验证结果：**159.
                    val cjkClosing = c == '*' && beforePunctuation && after != null &&
                        (after.isCjkLetter() || (count == 2 && Character.isDigit(after) &&
                            source[i - 1] in "：，。；！？、）】》」』”’"))
                    val left = !afterSpace && (!afterPunctuation || beforeSpace || beforePunctuation || cjkOpening)
                    val right = !beforeSpace && (!beforePunctuation || afterSpace || afterPunctuation || cjkClosing)
                    flush(); tokens += Token(delimiter = c, count = count,
                        open = left && (c != '_' || !right || beforePunctuation),
                        close = right && (c != '_' || !left || afterPunctuation),
                        pendingOpen = after == null && (c != '_' || beforeSpace || beforePunctuation),
                        origins = cancel.trace?.positions(cancel.slice(source, i, end)))
                    i = end; continue
                }
                append(i, end); i = end; continue
            }
            if (c == '&') {
                val offset = source.substring(i + 1, minOf(source.length, i + 13)).indexOf(';')
                val semicolon = (i + 1 + offset).takeIf { offset > 0 }
                if (semicolon != null) {
                    val decoded = entity(source.substring(i + 1, semicolon))
                    if (decoded != null) { replacement(decoded, semicolon + 1); i = semicolon + 1; continue }
                }
            }
            val end = literalEnd(source, i + 1, cancel)
            append(i, end)
            i = end
        }
        flush()
        return delimiters(tokens, depth, cancel, pendingTail = pendingTail)
    }

    private fun Int.isMarkdownPunctuation(): Boolean = when (Character.getType(this)) {
        Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(), Character.MATH_SYMBOL.toInt(),
        Character.CURRENCY_SYMBOL.toInt(), Character.MODIFIER_SYMBOL.toInt(), Character.OTHER_SYMBOL.toInt() -> true
        else -> false
    }

    private fun Int.isCjkLetter(): Boolean = Character.isLetter(this) && when (Character.UnicodeScript.of(this)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> true
        else -> false
    }

    private fun imagePrefix(source: String, bracket: Int): Boolean {
        if (source.getOrNull(bracket - 1) != '!') return false
        var cursor = bracket - 2
        while (cursor >= 0 && source[cursor] == '\\') cursor--
        return (bracket - 2 - cursor) % 2 == 0
    }

    private class DelimiterBudget(var remaining: Int)

    private fun delimiters(tokens: List<Token>, depth: Int, cancel: ParseCheck,
        budget: DelimiterBudget = DelimiterBudget(tokens.size * 32 + 64),
        pendingTail: Boolean = false,
    ): List<MarkdownInline> {
        val input = tokens.toMutableList()
        val result = mutableListOf<MarkdownInline>()
        val failed = mutableSetOf<Pair<Char, Int>>()
        var i = 0
        while (i < input.size) {
            cancel.step()
            if (budget.remaining <= 0) {
                input.subList(i, input.size).forEach {
                    cancel.step()
                    result += it.node ?: literalToken(it, cancel)
                }
                break
            }
            val t = input[i]
            if (t.node != null) { result += t.node; i++; continue }
            val key = t.delimiter to t.count
            var closing = -1
            var inside = 0
            var opening = t.count
            var split = 0
            if (t.open && depth < MAX_DEPTH && key !in failed) {
                var pending = 0
                var sawCloser = false
                for (j in i + 1 until input.size) {
                    cancel.step()
                    if (--budget.remaining <= 0) break
                    val next = input[j]
                    if (next.node != null || next.delimiter != t.delimiter) continue
                    var available = next.count
                    if (next.close) {
                        sawCloser = true
                        val innerClose = minOf(pending, available)
                        pending -= innerClose; available -= innerClose
                        if (available >= opening) { closing = j; inside = innerClose; break }
                        if (t.delimiter != '~' && available > 0 && opening > available &&
                            !(pendingTail && j == input.lastIndex)) {
                            split += available
                            opening -= available
                            available = 0
                        }
                    }
                    if (next.open) pending += available
                }
                if (closing < 0 && !sawCloser) failed += key
            }
            val virtualClose = closing < 0 && pendingTail && t.open && depth < MAX_DEPTH && budget.remaining > 0
            if (virtualClose) closing = input.size
            if (closing >= 0) {
                val close = if (virtualClose) t.copy(count = opening, open = false, close = true) else input[closing]
                val inner = input.subList(i + 1, closing).toMutableList()
                if (split > 0) inner.add(0, t.copy(count = split, origins = t.origins?.takeLast(split)?.toIntArray()))
                // A shared *** run can finish inner emphasis or start an adjacent one:
                // **bold *italic*** versus **bold***italic*.
                if (inside > 0) inner += close.copy(count = inside, open = false, origins = close.origins?.take(inside)?.toIntArray())
                val remaining = close.count - opening - inside
                if (remaining > 0) input[closing] = close.copy(count = remaining, origins = close.origins?.takeLast(remaining)?.toIntArray())
                // Inherit the old renderer's virtual EOF: only the display AST receives closure.
                if (virtualClose && inner.lastOrNull()?.let { it.node == null && it.delimiter == t.delimiter && it.close && it.count < opening } == true) {
                    inner.removeAt(inner.lastIndex)
                }
                var content = delimiters(inner, depth + 1, cancel, budget, pendingTail && virtualClose)
                if (t.delimiter == '~') content = listOf(MarkdownInline.Strike(content))
                else {
                    var count = opening
                    while (count > 0) {
                        cancel.step()
                        val use = if (count >= 2) 2 else 1
                        content = listOf(MarkdownInline.Emphasis(content, bold = use == 2, italic = use == 1))
                        count -= use
                    }
                }
                result += content; i = if (remaining > 0) closing else closing + 1
            } else {
                if (split > 0) {
                    result += literalToken(t, cancel, opening)
                    input[i] = t.copy(count = split, origins = t.origins?.takeLast(split)?.toIntArray())
                    continue
                }
                if (!pendingTail || i != input.lastIndex || !t.pendingOpen) {
                    result += literalToken(t, cancel)
                }
                i++
            }
        }
        return result
    }

    // Like the original renderer's EOF projection, hold an unfinished link, never its raw URL.
    private fun pendingLinkStart(source: String, cancel: ParseCheck): Int? {
        val brackets = ArrayDeque<Int>()
        val codes = codeEnds(source, cancel)
        val work = LinkWork(source.length)
        var closedStart: Int? = null
        var closedEnd = -1
        var noMoreAngles = false
        var i = 0
        fun opening(at: Int) = if (imagePrefix(source, at)) at - 1 else at
        while (i < source.length) {
            cancel.step()
            val c = source[i]
            if (c == '\\') { i += 2; continue }
            if (c == '`') {
                val end = codes[i] ?: break
                i = end.second; continue
            }
            if (c == '<' && !noMoreAngles) {
                val end = source.indexOf('>', i + 1)
                if (end >= 0) { i = end + 1; continue }
                noMoreAngles = true
            }
            if (c == '[') brackets.addLast(i)
            if (c == ']' && brackets.isNotEmpty()) {
                val open = brackets.removeLast()
                closedStart = open; closedEnd = i
                if (source.getOrNull(i + 1) == '(') {
                    var incomplete = false
                    val destination = linkDestination(source, i + 1, work, cancel) { incomplete = true }
                    if (incomplete || work.exhausted) return opening(open)
                    if (destination != null) { i = destination.second; continue }
                }
            }
            i++
        }
        val pending = brackets.firstOrNull() ?: closedStart?.takeIf { closedEnd == source.lastIndex }
        return pending?.let(::opening)
    }

    private fun linkDestination(s: String, start: Int, work: LinkWork, cancel: ParseCheck,
        onIncomplete: (() -> Unit)? = null,
    ): Pair<String, Int>? {
        if (!work.spend() || s.getOrNull(start) != '(') return null
        var i = start + 1
        val angled = s.getOrNull(i) == '<'
        if (angled) i++
        val begin = i
        var nested = 0
        while (i < s.length) {
            cancel.step()
            if (!work.spend()) return null
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                if (!work.spend()) return null
                i += 2; continue
            }
            if (angled && c == '>') break
            if (!angled && c == '(') nested++
            if (!angled && c == ')') { if (nested == 0) break else nested-- }
            if (c == '\n' || (!angled && c.isWhitespace())) break
            i++
        }
        if (i == begin) { if (i == s.length) onIncomplete?.invoke(); return null }
        val urlEnd = i // Do not copy a potentially huge URL for a failed candidate.
        if (angled) {
            if (s.getOrNull(i) != '>') { if (i == s.length) onIncomplete?.invoke(); return null }
            i++
        }
        val beforeSpace = i
        while (s.getOrNull(i) == ' ' || s.getOrNull(i) == '\t') {
            cancel.step()
            if (!work.spend()) return null
            i++
        }
        if (i > beforeSpace && (s.getOrNull(i) == '"' || s.getOrNull(i) == '\'')) {
            val delimiter = s[i++]
            // No unbudgeted indexOf/substring: even an unclosed quoted title shares the
            // same whole-inline budget as URL scans, whitespace and unsuccessful candidates.
            while (i < s.length) {
                cancel.step()
                if (!work.spend()) return null
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    if (s[i + 1] == '\n') return null
                    if (!work.spend()) return null
                    i += 2; continue
                }
                if (c == delimiter || c == '\n') break
                i++
            }
            if (s.getOrNull(i) != delimiter) { if (i == s.length) onIncomplete?.invoke(); return null }
            i++
            while (s.getOrNull(i) == ' ' || s.getOrNull(i) == '\t') {
                cancel.step()
                if (!work.spend()) return null
                i++
            }
        }
        if (s.getOrNull(i) != ')') { if (i == s.length) onIncomplete?.invoke(); return null }
        // Reserve both the copy and the subsequent safety validation before allocating.
        // No decoding/normalizing a potentially dangerous URL.
        if (!work.spend((urlEnd - begin).toLong() * 2)) return null
        return s.substring(begin, urlEnd) to i + 1
    }

    private fun entity(name: String): String? = when (name) {
        "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> "\u00a0"
        else -> {
            val code = when {
                name.startsWith("#x", true) -> name.drop(2).toIntOrNull(16)
                name.startsWith('#') -> name.drop(1).toIntOrNull()
                else -> null
            }
            code?.takeIf { Character.isValidCodePoint(it) && it !in 0xD800..0xDFFF && it != 0 }
                ?.let { String(Character.toChars(it)) }
        }
    }
}
