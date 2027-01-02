package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrBook
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

// A cache-hit test must control BOTH the owner veto and the allocator. The
// real ledger still rejects optional allocations at its normal pressure limit.
internal fun testMarkdownWindow(book: DmrBook = DmrBook(64L * 1024 * 1024)) =
    ChatCacheWindow(DmrArea.MARKDOWN, admit = book::cache, pressure = { book.level })

class MarkdownProjectionCacheTest {
    @Test fun ledgerVetoStillOverridesAnUnconstrainedMarkdownOwner() {
        val book = DmrBook(64L * 1024 * 1024)
        book.sample(1L, book.limit)
        assertTrue(book.level > 0)
        val projections = MarkdownProjectionCache(memory = testMarkdownWindow(book))
        val documents = MarkdownDocumentCache(memory = testMarkdownWindow(book))
        val text = "不保留"
        projections.put(projection(text))
        documents.put(text, parser, false, MarkdownParser.parseDocument(text))
        assertNull(projections.get(listOf(text), parser))
        assertNull(documents.get(text, parser, false))
        assertEquals(0L, projections.sourceCharge())
    }

    @Test fun viewportCursorSurvivesOnlyCompatibleSingleBodyHandoffs() {
        val original = MarkdownTypingSource("part", "abc")
        val body = AssistantWorkflowContent(null, emptyList(), listOf(MessageContentUi.Text("part", "abc")))
        assertEquals(original, body.singleViewportBody())
        assertNull(body.copy(steps = body.body).singleViewportBody())
        assertNull(body.copy(body = body.body + body.body).singleViewportBody())
        assertNull(body.copy(pending = body.body).singleViewportBody())
        assertNull(body.copy(leading = body.body).singleViewportBody())
        val owner = ViewportBodyOwner()
        val ink = MarkdownInk(3, original)
        owner.acquire(ink)
        owner.prepare(original.copy(text = "abcdef"))
        assertTrue(ink.detached)
        assertEquals(3, ink.feedbackFrontier)
        assertEquals(0, ink.paintedLength(0))
        assertFalse(ink.hasPaintedGlyph)
        owner.prepare(original.copy(text = "abd"))
        assertFalse(ink.detached)
        owner.acquire(ink)
        owner.prepare(original.copy(id = "other"))
        assertFalse(ink.detached)
        owner.acquire(ink)
        val successor = ViewportBodyOwner()
        successor.acquire(ink)
        owner.release()
        assertTrue(ink.detached)
        successor.prepare(null)
        assertFalse(ink.detached)
        assertEquals(3.0, ink.position, 0.0)
    }

    @Test fun changingWorkflowKeepsOnlyExactSpentLeadingLane() {
        val lead = MessageContentUi.Text("intro", "**前文**")
        val thought = MessageContentUi.Reasoning(app.daiyu.android.domain.ReportedReasoning("thought", "想"))
        val section = AssistantWorkflowContent(null, listOf(thought), emptyList(), leading = listOf(lead))
        val source = checkNotNull(section.viewportLeading())
        assertEquals(MarkdownTypingSource("intro", "**前文**"), source)
        assertNull(section.singleViewportBody())
        assertNull(section.copy(body = listOf(lead)).viewportLeading())
        assertNull(section.copy(pending = listOf(lead)).viewportLeading())
        assertNull(section.copy(leading = listOf(lead, lead)).viewportLeading())
        assertNull(section.copy(sections = listOf(section)).viewportLeading())
        assertNull(section.copy(steps = emptyList()).viewportLeading())
        val parser = MarkdownParserIdentity(defaultMarkdownParser)
        val ctl = ReplyPresentationControl("row", initiallyLive = true)
        assertNull(ctl.leadingInk("body:row", parser, 7L, source))
        val lane = ctl.lane("body:row", parser, 7L) { listOf(source) }
        assertEquals(listOf(source), lane.baseline)
        val ink = MarkdownInk(2, source)
        lane.inks[source.id] = ink
        assertSame(ink, ctl.leadingInk("body:row", parser, 7L, source))
        assertNull(ctl.leadingInk("body:other", parser, 7L, source))
        assertNull(ctl.leadingInk("body:row", parser, 8L, source))
        assertNull(ctl.leadingInk("body:row", parser, 7L, source.copy(text = "前文")))
        val owner = ViewportBodyOwner()
        owner.acquire(ink, isLeading = true)
        owner.offerLeading(source, "前文")
        owner.prepare(source, isLeading = true)
        assertTrue(ink.detached)
        assertEquals("前文", owner.displayedLeading(source))
        assertNull(owner.displayedLeading(source.copy(text = "**改文**")))
        assertNull(owner.displayedLeading(source.copy(id = "answer")))
        owner.prepare(source.copy(text = source.text + "后"), isLeading = true)
        assertNull(owner.displayedLeading(source))
        assertFalse(ink.detached)
        owner.acquire(ink, isLeading = true)
        owner.prepare(source)
        assertFalse(ink.detached)
        ink.targetLength(3)
        assertNull(ctl.leadingInk("body:row", parser, 7L, source))
        assertEquals(0, ink.paintedLength(0))
        assertFalse(ink.hasPaintedGlyph)
    }

    @Test fun completedBlockBudgetDoesNotInvalidateOnAppendButRetractionStillDoes() {
        val parent = mutableIntStateOf(15)
        val budget = markdownVisibility(parent, 2, 8)
        val observer = SnapshotStateObserver { it() }
        var invalidations = 0
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            observer.observeReads("placement", { invalidations++ }) { assertEquals(8, budget.value) }
            parent.intValue = 300
            Snapshot.sendApplyNotifications()
            assertEquals(0, invalidations)
            parent.intValue = 4
            Snapshot.sendApplyNotifications()
            assertEquals(1, invalidations)
            assertEquals(2, budget.value)
        } finally { observer.stop(); observer.clear() }
    }

    @Test fun completeStripRejectsFrontierLivePauseStopAndOutstandingInk() {
        val ink = MarkdownInk(10)
        val ctl = ReplyPresentationControl("row", initiallyLive = false)
        val retained = ReplyPlayback(ctl, runtimePaused = false)
        assertTrue(ink.staticStrip(0, 9, retained))
        assertFalse(ink.staticStrip(0, 10, retained))
        assertFalse(ink.staticStrip(1, Int.MAX_VALUE, retained))
        assertFalse(ink.staticStrip(-1, 3, null))
        assertFalse(ink.staticStrip(0, 3, retained.copy(runtimePaused = true)))
        ink.targetLength(11)
        assertFalse(ink.staticStrip(0, 3, null))
        ink.targetLength(10)
        ctl.observeLive()
        assertFalse(ink.staticStrip(0, 3, retained))
        ctl.finish()
        assertTrue(ink.staticStrip(0, 3, retained))
        ink.detached = true
        assertFalse(ink.staticStrip(0, 3, retained))
        ink.detached = false
        ctl.stopAtVisible()
        assertFalse(ink.staticStrip(0, 3, retained))
        assertEquals(0, ink.paintedLength(0))
    }

    @Test fun motionWindowIncludesBothPartialRowsButNotTheTouchingEdge() {
        val edges = intArrayOf(0, 12, 40, 55, 95)
        fun check(top: Float, first: Int, end: Int) {
            val span = requireNotNull(movingRows(edges, top, 28))
            assertEquals(first, span.first)
            assertEquals(end, span.end)
        }
        check(-12f, 1, 2)
        check(-11.75f, 0, 2)
        check(-12.25f, 1, 3)
        check(-95f, 4, 4)
        check(28f, 0, 0)
        assertNull(movingRows(edges, Float.NaN, 33))
        assertNull(movingRows(edges, 1f, 0))
    }

    @Test fun streamingCheckpointKeepsExactTreeAndDisplayThroughEveryAppend() = runBlocking {
        val docs = listOf(
            "A **bold**\n\n|a|b|\n|---|---|\n|1|2|\n|3|4|\n\n# Next\n\ntext\n---\n\nend",
            "- one\n\n  two\n\n- three\n\n> four\n>\n> five\n\ntitle\n===\n\n**more**",
            "# t\n\n```text\nx\n\ny\n```\n\nbody\n\n    literal\n\n    more\n\nfinish",
            "a\n\nheader\n\ntail\r\n\r\n[link](https://example.org)\n\nlast",
            "intro\n\n# 中英\n\n| x | y |\n|:-|-:|\n|`a|b`|c|\n\n> quoted\n\ntail"
        )
        for (doc in docs) {
            var previous: MarkdownProjection? = null
            val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
            var borrowed = 0
            for (n in 1..doc.length) {
                val source = doc.take(n)
                val next = projectMarkdown(listOf(source), streamingMarkdownParser, cache, previous)
                val whole = MarkdownParser.parseStreaming(source)
                assertEquals("at $n", whole, next.blocksAt(0))
                assertEquals(markdownBlocksDisplayText(whole), next.displayTextAt(0))
                val old = previous
                val priorMark = old?.streamingRoot?.mark
                if (old != null && priorMark != null && '\r' !in source) {
                    for (i in 0 until priorMark.blocks) {
                        assertSame(old.blocksAt(0)!![i], next.blocksAt(0)!![i]); borrowed++
                    }
                }
                if ('\r' in source) assertNull(next.streamingRoot)
                previous = next
            }
            assertTrue(borrowed > 0)
            val rewrite = projectMarkdown(listOf("not an append"), streamingMarkdownParser, cache, previous)
            assertEquals(MarkdownParser.parseStreaming("not an append"), rewrite.blocksAt(0))
            assertNull(rewrite.streamingRoot)
            val settled = projectMarkdown(listOf(doc), defaultMarkdownParser, cache, previous)
            assertEquals(MarkdownParser.parse(doc), settled.blocksAt(0))
            assertNull(settled.streamingRoot)
        }
    }

    @Test fun columnClipKeepsBothEdgesAndANativeHeightWitnessIncludingBit31() {
        val widths = intArrayOf(100, 150, 110, 130, 90, 180)
        assertEquals(3, visibleTableColumns(widths, 0, 250))
        assertEquals(7, visibleTableColumns(widths, 1, 250))
        assertEquals(6, visibleTableColumns(widths, 100, 260))
        assertEquals(48, visibleTableColumns(widths, 490, 270))
        assertEquals(-1, visibleTableColumns(widths, 0, 760))
        assertEquals(-1, visibleTableColumns(widths, 760, 10))
        assertEquals(-1, visibleTableColumns(widths, 0, 0))
        assertEquals(-1, visibleTableColumns(widths, -1, 150))
        assertEquals(-1, visibleTableColumns(IntArray(33) { 100 }, 0, 80))
        assertEquals(Int.MIN_VALUE, visibleTableColumns(IntArray(32) { 10 }, 310, 10))
        assertEquals(3, nativeTableColumns(3, 10, 6))
        assertEquals(11, nativeTableColumns(3, 24, 6))
        assertEquals(Int.MIN_VALUE or 1, nativeTableColumns(1, Int.MIN_VALUE, 32))
        assertEquals(-1, nativeTableColumns(31, 32, 6))
        assertEquals(-1, nativeTableColumns(3, 0, 6))
        assertEquals(-1, nativeTableColumns(3, 64, 6))
    }

    @Test fun equalHeightsAfterFontResolutionCannotReuseAStaleWitness() {
        val high = mutableIntStateOf(3)
        val state = ShortNativeEdges(2) { bits ->
            exactEdges(1, 5, 4, { if (it.text.toInt() == high.intValue) 24 else 12 }, witnesses = bits) { i, j ->
                TableCellShape(100, TextStyle.Default, if (i == 0) j.toString() else "7")
            }
        }
        val first = state.value
        assertArrayEquals(intArrayOf(0, 28, 44), first)
        assertArrayEquals(intArrayOf(8, 31), state.witnesses(first))
        high.intValue = 1
        val next = state.value
        assertArrayEquals(first, next)
        assertNull(state.witnesses(first))
        assertArrayEquals(intArrayOf(2, 31), state.witnesses(next))
    }

    @Test fun appliedPrefixReusesOnlySameBlocksAndSamePositionTableRows() {
        val root = "# Title\n\nHi **there**\n\n|A|B|C|D|\n|---|---|---|---|\n|A|B|C|D|\n|1|2|3|4|\n|5|6|7|8|"
        val first = MarkdownParser.parse(root)
        val old = bodyRevealPlan(first, null)
        val prior = tableRevealRows(first.last() as MarkdownBlock.Table, null)
        val parsed = MarkdownParser.parse("$root\n|9|10|11|12|\n\nNext")
        val next = reuseMarkdownBlocks(first, parsed)
        assertEquals(parsed, next)
        val plan = bodyRevealPlan(next, old)
        assertSame(old.slots[0], plan.slots[0]); assertSame(old.slots[1], plan.slots[1])
        assertEquals(markdownLeafEnds(parsed), plan.ends)
        assertEquals(parsed.map(::markdownBlockLength), plan.slots.map { it.third })
        val table = next.filterIsInstance<MarkdownBlock.Table>().single()
        val rows = tableRevealRows(table, prior)
        for (i in prior.offsets.indices) {
            assertSame(prior.offsets[i], rows.offsets[i]); assertSame(prior.lengths[i], rows.lengths[i])
        }
        val revised = table.copy(rows = listOf(table.rows.first().map { listOf(app.daiyu.android.MarkdownInline.Text("longer")) }) + table.rows.drop(1))
        val changed = tableRevealRows(revised, rows)
        assertEquals(markdownTableCellOffsets(revised), changed.offsets)
        assertNotSame(rows.offsets[2], changed.offsets[2])
        assertSame(rows.lengths[2], changed.lengths[2])
        val hidden = revised.copy(headerVisible = false)
        assertEquals(markdownTableCellOffsets(hidden), tableRevealRows(hidden, changed).offsets)
        val replacement = MarkdownParser.parse("> changed\n\n- item\n- more\n\n---")
        assertEquals(markdownLeafEnds(replacement), bodyRevealPlan(replacement, plan).ends)
    }

    @Test fun sealedTableNeedsCurrentCompleteOwnerAndStrictlyEarlierFeedback() {
        val source = MarkdownTypingSource("part", "0123456789")
        val ink = MarkdownInk(10, source)
        val publication = MarkdownPaintPublication()
        val body = SealedTableBody(source, 10)
        fun allows(start: Int = 1, length: Int = 8) = body.permits(ink, publication, start, length)
        assertFalse(allows())
        publication.inks[source.id] = ink
        assertTrue(allows())
        assertFalse(allows(1, 9))
        assertFalse(allows(-1, 9))
        assertFalse(allows(1, 0))
        assertFalse(allows(Int.MAX_VALUE, 2))
        assertFalse(SealedTableBody(source.copy(text = "9876543210"), 10).permits(ink, publication, 1, 8))
        assertFalse(SealedTableBody(source, 9).permits(ink, publication, 1, 7))
        ink.detached = true
        assertFalse(allows())
        ink.detached = false
        ink.targetLength(11)
        assertFalse(allows())
        ink.targetLength(10)
        assertTrue(allows())
        publication.inks[source.id] = MarkdownInk(10, source)
        assertFalse(allows())
        assertEquals(0, ink.paintedLength(1))
        assertFalse(ink.hasPaintedGlyph)
    }

    private val parser: (String) -> List<MarkdownBlock> = MarkdownParser::parse
    private fun projection(vararg sources: String) = MarkdownProjection(sources.toList(),
        sources.associateWith(parser), parser)

    @Test fun shortTablesReuseOnlyIdenticalShapesAndRebuildEachRowAtItsOwnOffset() {
        val cache = ShortTableCellHeights<Int> { a, b -> a == b }
        val plain = TableCellShape(96, TextStyle.Default, "Aa")
        val collision = plain.copy(text = "BB")
        val header = plain.copy(style = plain.style.copy(fontWeight = FontWeight.Bold))
        val narrow = plain.copy(width = 95)
        assertEquals(plain.hashCode(), collision.hashCode())
        val sizes = mapOf(plain to 12, collision to 24, header to 18, narrow to 36)
        val measured = mutableListOf<TableCellShape>()
        val first = cache.bind(1) { { cell -> measured += cell; sizes.getValue(cell) } }
        val rows = listOf(listOf(header, header), listOf(plain, collision),
            listOf(narrow, collision), listOf(plain, plain))
        assertArrayEquals(intArrayOf(0, 22, 50, 90, 106), exactEdges(3, 2, 4, first) { i, j -> rows[i][j] })
        assertEquals(listOf(header, plain, collision, narrow), measured)

        val next = cache.bind(1) { error("unchanged environment") }
        val reordered = listOf(rows[0], rows[3], rows[1], rows[2])
        assertArrayEquals(intArrayOf(0, 24, 42, 72, 114), exactEdges(3, 2, 6, next) { i, j -> reordered[i][j].copy() })
        assertEquals(4, measured.size)
    }

    @Test fun frozenShortMissReusesLiveHeightsButNotRowsAndTracksNewFonts() {
        val cache = ShortTableCellHeights<Int> { a, b -> a == b }
        val body = TextStyle.Default
        val title = body.copy(fontWeight = FontWeight.Bold)
        val columns = listOf(TableCellMetrics(90, title, body), TableCellMetrics(90, title, body))
        val font = mutableIntStateOf(10)
        var shaped = 0
        val height = cache.bind(1) { { cell ->
            shaped++
            font.intValue + if (cell.style == title) 2 else if (cell.text == "BB") 8 else 0
        } }
        val first = listOf("Aa", "Aa", "BB", "Aa", "Aa", "Aa", "BB", "BB")
        val live = exactEdges(3, 2, 1, height) { i, j ->
            TableCellShape(90, if (i == 0) title else body, first[2 * i + j])
        }
        assertArrayEquals(intArrayOf(0, 13, 32, 43, 62), live)
        val frozen = listOf("Aa", "Aa", "Aa", "Aa", "BB", "Aa", "BB", "BB")
        val bound = cache.bind(1) { error("new resolver") }
        val returning = derivedStateOf { frozenTableEdges(frozen, columns, 3, bound) }
        assertArrayEquals(intArrayOf(0, 15, 28, 49, 70), returning.value)
        assertEquals(3, shaped)
        font.intValue = 13
        Snapshot.sendApplyNotifications()
        assertArrayEquals(intArrayOf(0, 18, 34, 58, 82), returning.value)
        assertEquals(6, shaped)
        val resized = columns.map { it.copy(width = 89) }
        assertArrayEquals(returning.value, frozenTableEdges(frozen, resized, 3, bound))
        assertEquals(9, shaped)
    }

    @Test fun shortTableHeightHitsObserveFontChangesOnMountedAndReturningTables() {
        val font = mutableIntStateOf(10)
        val cache = ShortTableCellHeights<Int> { a, b -> a == b }
        val cell = TableCellShape(72, TextStyle.Default, "字体😀")
        var measurements = 0
        val height = cache.bind(1) { { measurements++; font.intValue } }
        fun table() = derivedStateOf { exactEdges(3, 1, 2, height) { _, _ -> cell } }
        assertEquals(48, table().value.last())
        val mounted = table()
        var invalidations = 0
        val observer = SnapshotStateObserver { it() }
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            // The second table only saw a hit. Its measure scope must still subscribe.
            observer.observeReads("measure", { invalidations++ }) { assertEquals(48, mounted.value.last()) }
            assertEquals(1, measurements)
            font.intValue = 15
            Snapshot.sendApplyNotifications()
            assertEquals(1, invalidations)
            assertArrayEquals(intArrayOf(0, 17, 34, 51, 68), mounted.value)
            assertEquals(2, measurements)
        } finally { observer.stop(); observer.clear() }
        font.intValue = 23
        Snapshot.sendApplyNotifications()
        assertEquals(100, table().value.last())
        assertEquals(3, measurements)
    }

    @Test fun replacedShortTableEnvironmentCannotBeRefilledByAnOldReader() {
        val cache = ShortTableCellHeights<Any> { a, b -> a === b }
        val cell = TableCellShape(100, TextStyle.Default, "row")
        val original = Any()
        val old = cache.bind(original) { { 10 } }
        assertEquals(10, old(cell))
        var calls = 0
        val current = cache.bind(Any()) { { calls++; 20 } }
        assertEquals(20, current(cell))
        assertEquals(10, old(cell))
        val other = cell.copy(text = "other")
        assertEquals(10, old(other))
        assertEquals(20, current(other))
        assertEquals(20, current(cell))
        assertEquals(2, calls)
        val restored = cache.bind(original) { { 30 } }
        assertEquals(10, old(cell))
        assertEquals(30, restored(cell))
    }

    @Test fun shortTableHeightsEvictByAccessOrderAndUtf16ChargeAndBypassOversizeCells() {
        val cache = ShortTableCellHeights<Int>(maxCells = 2, maxChars = 5) { a, b -> a == b }
        var calls = 0
        val height = cache.bind(1) { { ++calls } }
        fun read(text: String) = height(TableCellShape(80, TextStyle.Default, text))
        assertEquals(1, read("a"))
        assertEquals(2, read("b"))
        assertEquals(1, read("a"))
        assertEquals(3, read("c"))
        assertEquals(4, read("b")) // entry cap evicted the least recently used cell
        assertEquals(5, read("😀😀x")) // exactly five UTF-16 units; both old keys must leave
        assertEquals(6, read("😀😀xy"))
        assertEquals(7, read("😀😀xy"))
        assertEquals(5, read("😀😀x"))
        assertEquals(8, read("b"))
    }

    // Cache-hit assertions require a known pressure state, not leftover allocations
    // from unrelated tests in the Gradle worker. Exercise both admission paths.
    @Test fun pressureDropsBothCachesAndNormalAdmissionCanResume() {
        var pressure = false
        val projections = MarkdownProjectionCache(memory = testMarkdownWindow(), constrained = { pressure })
        val documents = MarkdownDocumentCache(memory = testMarkdownWindow(), constrained = { pressure })
        val old = "旧段落"
        val next = "新增内容"
        fun store(text: String) {
            projections.put(projection(text))
            documents.put(text, parser, false, MarkdownParser.parseDocument(text))
        }
        store(old)
        val borrowed = requireNotNull(projections.get(listOf(old), parser))
        val mapped = requireNotNull(documents.get(old, parser, false))
        pressure = true
        store(next)
        for (source in listOf(old, next)) {
            assertNull(projections.get(listOf(source), parser))
            assertNull(documents.get(source, parser, false))
        }
        assertEquals(0L, projections.sourceCharge())
        assertEquals(borrowed.blocks[old], mapped.window(0, old.length))
        pressure = false
        store(next)
        assertNotNull(projections.get(listOf(next), parser))
        assertNotNull(documents.get(next, parser, false))
    }

    @Test fun trimReleasesBothCachesWithoutInvalidatingBorrowedOrArchivedDocuments() {
        val projections = MarkdownProjectionCache(memory = testMarkdownWindow())
        val documents = MarkdownDocumentCache(memory = testMarkdownWindow())
        val source = "**历史消息** 一段完整正文"
        val projection = projection(source)
        val mapped = MarkdownParser.parseDocument(source)
        val turn = ChatTurnUi.Assistant("id", finalText = source,
            finalContent = listOf(MessageContentUi.Text("body", source)))
        val archive = PreparedHistoryMarkdown(listOf(turn)) {}
        projections.put(projection)
        documents.put(source, parser, false, mapped)
        assertNotNull(projections.get(listOf(source), parser))
        assertSame(mapped, documents.get(source, parser, false))
        trimMarkdownCaches(projections, documents)
        assertEquals(0L, projections.sourceCharge())
        assertNull(projections.get(listOf(source), parser))
        assertNull(documents.get(source, parser, false))
        assertEquals(projection.blocks[source], mapped.window(0, source.length))
        assertEquals(mapped.blocks, archive.projection(listOf(source), emptyList())?.blocksAt(0))
    }

    @Test fun exactCompletedProjectionReturnsWithoutReparsing() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val calls = AtomicInteger()
        val parse: (String) -> List<MarkdownBlock> = { calls.incrementAndGet(); parser(it) }
        val sources = listOf("**first**", "second")
        val first = projectMarkdown(sources, parse, cache)
        val returned = projectMarkdown(sources, parse, cache)
        assertEquals(2, calls.get())
        assertEquals(sources, returned.sources)
        assertSame(first.blocks, returned.blocks)
        assertSame(parse, returned.parser)
        assertNull(cache.get(sources.reversed(), parse))
        assertNull(cache.get(listOf("**first** appended", "second"), parse))
        assertNull(cache.get(listOf("**fir"), parse))
    }

    @Test fun cachedDisplayCoordinatesNeverWalkTheAstOnTheConsumerThread() = runBlocking {
        val reads = AtomicInteger()
        val parse: (String) -> List<MarkdownBlock> = { source ->
            val blocks = parser(source)
            object : List<MarkdownBlock> by blocks {
                override fun iterator(): Iterator<MarkdownBlock> { reads.incrementAndGet(); return blocks.iterator() }
            }
        }
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val source = "Stable **paragraph**.\n\nH1 | H2\n--- | ---\na | b\n\nTail"
        val projected = projectMarkdown(listOf(source), parse, cache)
        val before = reads.get()
        repeat(100) {
            val prepared = cache.getPrepared(listOf(source), parse)!!
            assertSame(projected.displayText.getValue(source), prepared.displayText.getValue(source))
            assertEquals(projected.displayText.getValue(source).length,
                markdownTypingBaselineLength(prepared, listOf(source), allowPrefix = false))
        }
        assertEquals("Cache lookup and baseline preparation must not traverse the AST", before, reads.get())
    }

    @Test fun parserIdentityDoesNotBorrowAnEqualParsersAst() {
        class EqualParser : (String) -> List<MarkdownBlock> {
            override fun invoke(source: String) = parser(source)
            override fun equals(other: Any?) = other is EqualParser
            override fun hashCode() = 1
        }
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val first = EqualParser()
        val second = EqualParser()
        assertEquals(MarkdownParserIdentity(first), MarkdownParserIdentity(first))
        assertNotEquals(MarkdownParserIdentity(first), MarkdownParserIdentity(second))
        val value = MarkdownProjection(listOf("**body**"), mapOf("**body**" to first("**body**")), first)
        val replacement = MarkdownProjection(value.sources, value.blocks, second)
        assertNotEquals("produceState must publish a distinct parser even when parser.equals is true", value, replacement)
        cache.put(value)
        assertNotNull(cache.get(value.sources, first))
        assertNull(cache.get(value.sources, second))
        assertSame(value.blocks["**body**"], cache.getBlocks("**body**", first))
        assertNull(cache.getBlocks("**body**", second))
    }

    @Test fun entryLimitEvictsLeastRecentlyUsedProjection() {
        val cache = MarkdownProjectionCache(maxEntries = 2, maxSourceChars = 100, memory = testMarkdownWindow())
        cache.put(projection("a")); cache.put(projection("b"))
        assertNotNull(cache.get(listOf("a"), parser))
        cache.put(projection("c"))
        assertNull(cache.get(listOf("b"), parser))
        assertNotNull(cache.get(listOf("a"), parser))
        assertNotNull(cache.get(listOf("c"), parser))
    }

    @Test fun sourceBudgetCountsReplacementOnceAndRejectsOversizedProjection() {
        val cache = MarkdownProjectionCache(maxEntries = 10, maxSourceChars = 5, memory = testMarkdownWindow())
        cache.put(projection("aa")); cache.put(projection("aa")); cache.put(projection("bbb"))
        assertNotNull(cache.get(listOf("aa"), parser))
        cache.put(projection("cc"))
        assertNull(cache.get(listOf("bbb"), parser))
        cache.put(projection("123456"))
        assertNull(cache.get(listOf("123456"), parser))
        assertNotNull(cache.get(listOf("aa"), parser))
        assertNotNull(cache.get(listOf("cc"), parser))
    }

    @Test fun retainedSourceListIsASnapshot() {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val sources = mutableListOf("original")
        cache.put(MarkdownProjection(sources, mapOf("original" to parser("original")), parser))
        sources[0] = "replacement"
        assertEquals(listOf("original"), cache.get(listOf("original"), parser)!!.sources)
        assertNull(cache.get(sources, parser))
    }

    @Test fun cancelledOrFailedParseCannotPublishIntoCache() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked: (String) -> List<MarkdownBlock> = {
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); parser(it)
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(listOf("blocked"), blocked, cache) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pending.cancel()
            release.countDown()
            pending.join()
            assertNull(cache.get(listOf("blocked"), blocked))
        } finally { release.countDown(); pending.cancelAndJoin() }
        val failed: (String) -> List<MarkdownBlock> = { error("parse failed") }
        try {
            projectMarkdown(listOf("failed"), failed, cache)
            fail("A failed parse must remain a failure")
        } catch (expected: IllegalStateException) {
            assertEquals("parse failed", expected.message)
        }
        assertNull(cache.get(listOf("failed"), failed))
    }

    @Test fun appendedMixedSourcesReuseOnlyExactCompletedSegments() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val calls = mutableListOf<String>()
        val parse: (String) -> List<MarkdownBlock> = { calls += it; parser(it) }
        val first = projectMarkdown(listOf("a"), parse, cache)
        val second = projectMarkdown(listOf("a", "b"), parse, cache)
        val third = projectMarkdown(listOf("a", "b", "c"), parse, cache)
        assertEquals(listOf("a", "b", "c"), calls)
        assertSame(first.blocks["a"], second.blocks["a"])
        assertSame(second.blocks["b"], third.blocks["b"])
        projectMarkdown(listOf("a changed", "b", "c"), parse, cache)
        assertEquals(listOf("a", "b", "c", "a changed"), calls)
        assertNotNull(cache.get(listOf("a", "b", "c"), parse))
    }

    @Test fun segmentLookupUsesParserIdentityAndTheExistingLruBudget() {
        val cache = MarkdownProjectionCache(maxEntries = 2, maxSourceChars = 4, memory = testMarkdownWindow())
        val other: (String) -> List<MarkdownBlock> = { parser(it) }
        cache.put(projection("aa")); cache.put(projection("bb"))
        assertNull(cache.getBlocks("aa", other))
        assertNotNull(cache.getBlocks("aa", parser))
        cache.put(projection("cc"))
        assertNull(cache.getBlocks("bb", parser))
        assertNotNull(cache.getBlocks("aa", parser))
        assertNotNull(cache.getBlocks("cc", parser))
        cache.put(projection("oversized"))
        assertNull(cache.getBlocks("oversized", parser))
    }

    @Test fun failureDoesNotCacheFreshSegmentsFromAnIncompleteProjection() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val calls = mutableListOf<String>()
        val parse: (String) -> List<MarkdownBlock> = {
            calls += it
            check(it != "fail") { "parse failed" }
            parser(it)
        }
        projectMarkdown(listOf("retained"), parse, cache)
        try {
            projectMarkdown(listOf("retained", "fresh", "fail"), parse, cache)
            fail("The incomplete projection must fail")
        } catch (expected: IllegalStateException) {
            assertEquals("parse failed", expected.message)
        }
        assertEquals(listOf("retained", "fresh", "fail"), calls)
        assertNotNull(cache.getBlocks("retained", parse))
        assertNull(cache.getBlocks("fresh", parse))
        assertNull(cache.get(listOf("retained", "fresh", "fail"), parse))
    }


    @Test fun cancellationDoesNotPublishFreshSegmentsBeforeTheWholeProjectionCompletes() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val parse: (String) -> List<MarkdownBlock> = {
            calls.incrementAndGet()
            if (it == "blocked") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            parser(it)
        }
        val sources = listOf("fresh", "blocked", "unseen")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(sources, parse, cache) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pending.cancel()
            release.countDown()
            pending.join()
            assertEquals(2, calls.get())
            assertNull(cache.get(sources, parse))
            assertNull(cache.getBlocks("fresh", parse))
            assertNull(cache.getBlocks("blocked", parse))
        } finally { release.countDown(); pending.cancelAndJoin() }
        projectMarkdown(sources, parse, cache)
        assertEquals(5, calls.get())
    }

}
