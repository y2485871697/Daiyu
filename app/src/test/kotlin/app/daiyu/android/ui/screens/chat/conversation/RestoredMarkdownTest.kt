package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class RestoredMarkdownTest {
    private fun message(vararg texts: String) = Message(MessageId("answer"), ConversationId("chat"), RunId("run"),
        Message.ASSISTANT_ROLE, texts.mapIndexed { i, text -> MessageBlock.Text("text-$i", text) }, RunStatus.COMPLETED)

    @Test fun imageMixedRecoveryPreparesTheActualSeparateSourcesWithinBudget() {
        val a = "a".repeat(100_000)
        val b = "b".repeat(100_000)
        val reference = MessageImageReference(MessageImageOwner("chat", "answer"),
            "00000000-0000-0000-0000-000000000001", "image/png", 1, "b".repeat(64), 1, 1)
        val original = message(a, b).copy(blocks = listOf(MessageBlock.Text("a", a), MessageBlock.Image(reference), MessageBlock.Text("b", b)))
        val cache = MarkdownProjectionCache()
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(listOf(a, b), calls)
        val turn = ChatTurnMapper.map(listOf(original)).single() as ChatTurnUi.Assistant
        val sources = turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text }
        assertEquals(listOf(a, b), sources)
        assertNotNull(cache.getPrepared(sources, parser))
        assertFalse(restoredMarkdownSources(listOf(original)).contains("$a\n\n$b"))
    }

    @Test fun longOrdinarySegmentsPrepareTheProductionSourcesInsteadOfAnUnusedJoinedCopy() {
        val first = "a".repeat(100_000)
        val second = "b".repeat(100_000)
        val original = message(first, second)
        val turn = ChatTurnMapper.map(listOf(original)).single() as ChatTurnUi.Assistant
        val sources = turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text }
        val cache = MarkdownProjectionCache()
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(listOf(first, second), sources)
        assertEquals(sources, calls)
        val prepared = cache.getPrepared(sources, parser)!!
        assertSame(parser, prepared.parser)
        sources.forEach { assertEquals(MarkdownParser.parse(it), prepared.blocks[it]) }
        assertNull(cache.getBlocks(turn.finalText, parser))
        assertNull(cache.getPrepared(sources, streamingMarkdownParser))
        assertEquals(original.blocks, listOf(MessageBlock.Text("text-0", first), MessageBlock.Text("text-1", second)))
    }

    @Test fun shortOrdinarySegmentsUseOnlyTheirRealEntryBudget() {
        val original = message("**first**", "second `code`")
        val cache = MarkdownProjectionCache(maxEntries = 2)
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        prepareRestoredMarkdown(listOf(original), cache, parser)
        val turn = ChatTurnMapper.map(listOf(original)).single() as ChatTurnUi.Assistant
        val sources = turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text }
        assertEquals(listOf("**first**", "second `code`"), sources)
        assertEquals(sources, calls)
        assertNotNull(cache.getPrepared(sources, parser))
        assertNull(cache.getBlocks(turn.finalText, parser))
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(sources, calls)
    }

    @Test fun completedHistorySegmentsMatchTheMappedBodyAndDoNotWarmJoinedCopies() {
        val original = message("tail").copy(historySegments = listOf(
            MessageHistorySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
                listOf(MessageBlock.Text("one", "**earlier**"))),
            MessageHistorySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
                listOf(MessageBlock.Text("two", "later `code`"))),
        ))
        val cache = MarkdownProjectionCache()
        prepareRestoredMarkdown(listOf(original), cache)
        val turns = ChatTurnMapper.map(listOf(original)).filterIsInstance<ChatTurnUi.Assistant>()
        val sources = turns.flatMap { it.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text } }
        assertEquals(listOf("**earlier**", "later `code`"), sources)
        assertNotNull(cache.getPrepared(sources, defaultMarkdownParser))
        assertNull(cache.getPrepared(listOf(sources.joinToString("\n\n")), defaultMarkdownParser))
    }

    @Test fun aSingleOrdinarySourceKeepsTheDefaultParserIdentity() {
        val original = message("**single**")
        val cache = MarkdownProjectionCache()
        prepareRestoredMarkdown(listOf(original), cache)
        val turn = ChatTurnMapper.map(listOf(original)).single() as ChatTurnUi.Assistant
        val sources = turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text }
        val prepared = cache.getPrepared(sources, defaultMarkdownParser)!!
        assertSame(defaultMarkdownParser, prepared.parser)
        assertEquals(MarkdownParser.parse("**single**"), prepared.blocks["**single**"])
        assertNull(cache.getPrepared(sources, streamingMarkdownParser))
    }

    @Test fun prewarmingACompositeCacheHitCannotEvictAnotherSelectedSource() {
        val cache = MarkdownProjectionCache(maxSourceChars = 2)
        var calls = 0
        val parser: (String) -> List<MarkdownBlock> = { calls++; MarkdownParser.parse(it) }
        cache.put(MarkdownProjection(listOf("a", "x"), mapOf("a" to MarkdownParser.parse("a"), "x" to MarkdownParser.parse("x")), parser))
        val messages = listOf(message("a"), message("b").copy(id = MessageId("b")))
        prepareRestoredMarkdown(messages, cache, parser)
        assertNotNull(cache.getPrepared(listOf("a", "b"), parser))
        assertEquals(1, calls)
        prepareRestoredMarkdown(messages, cache, parser)
        assertEquals(1, calls)
    }

    @Test fun restoredOrdinaryAndMixedBodiesHaveExactAstBeforeFirstLookup() {
        val original = message("**first**", "Second paragraph.")
        val cache = MarkdownProjectionCache()
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        prepareRestoredMarkdown(listOf(original), cache, parser)
        val turn = ChatTurnMapper.map(listOf(original)).single() as ChatTurnUi.Assistant
        val sources = turn.workflowContent().body.filterIsInstance<MessageContentUi.Text>().map { it.text }
        assertEquals(listOf("**first**", "Second paragraph."), sources)
        val ready = cache.getPrepared(sources, parser)!!
        assertEquals(sources, ready.sources)
        assertSame(parser, ready.parser)
        sources.forEach { assertEquals(MarkdownParser.parse(it), ready.blocks[it]) }
        assertNull(cache.getPrepared(listOf(turn.finalText), parser))
        val firstCalls = calls.toList()
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(firstCalls, calls)
        assertNull(cache.getPrepared(listOf("**first** changed"), parser))
        assertNull(cache.getPrepared(listOf("**first**"), { MarkdownParser.parse(it) }))
        assertEquals(listOf("**first**", "Second paragraph."), original.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
        assertEquals(RunStatus.COMPLETED, original.status)
    }

    @Test fun completedHistoryIsExpandedButRunningAndUserBodiesAreNotPrepared() {
        val original = message("tail").copy(historySegments = listOf(
            MessageHistorySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
                listOf(MessageBlock.Text("old", "**earlier**"))),
        ))
        val user = message("user input").copy(id = MessageId("user"), role = Message.USER_ROLE)
        val running = message("stream").copy(id = MessageId("live"), status = RunStatus.RUNNING)
        assertTrue(restoredMarkdownSources(listOf(original, user, running)).contains("**earlier**"))
        assertFalse(restoredMarkdownSources(listOf(original, user, running)).contains("user input"))
        assertFalse(restoredMarkdownSources(listOf(original, user, running)).contains("stream"))
    }

    @Test fun preparationKeepsTheNewestSourcesWithinTheExistingEntryAndCharacterBudgets() {
        val cache = MarkdownProjectionCache(maxEntries = 2, maxSourceChars = 5)
        assertEquals(listOf("bb", "aa"), cache.preparationSources(listOf("aa", "bb", "oversized", "aa")))
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        val messages = listOf(message("old"), message("bb").copy(id = MessageId("b")), message("aa").copy(id = MessageId("a")))
        prepareRestoredMarkdown(messages, cache, parser)
        assertEquals(listOf("bb", "aa"), calls)
        assertNull(cache.getPrepared(listOf("old"), parser))
        assertNotNull(cache.getPrepared(listOf("aa", "bb"), parser))
    }

    @Test fun newestDistinctSelectionStopsBeforeReadingAnUnneededPrefix() {
        val cache = MarkdownProjectionCache(maxEntries = 2, maxSourceChars = 5)
        val candidates = sequence {
            yield("aa")
            yield("oversized")
            yield("aa")
            yield("bbb")
            error("warm-up traversed the older prefix after filling its slots")
        }
        assertEquals(listOf("bbb", "aa"), cache.preparationSources(candidates))
        val disabled = MarkdownProjectionCache(constrained = { true })
        assertTrue(disabled.preparationSources(sequence<String> { error("read under pressure") }).isEmpty())
    }

    @Test fun cancellationDoesNotPublishTheInFlightRestorationSource() {
        val cache = MarkdownProjectionCache()
        val parser: (String) -> List<MarkdownBlock> = { MarkdownParser.parse(it) }
        var checks = 0
        try {
            prepareRestoredMarkdown(listOf(message("cancelled")), cache, parser) {
                if (++checks == 2) throw kotlinx.coroutines.CancellationException("closed")
            }
            fail("The cancelled parse must not publish")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertNull(cache.getBlocks("cancelled", parser))
    }

    @Test fun restoredReasoningHasExactPreparedAstWithoutRewritingItsSource() {
        val source = "**Planning concise warm Chinese story answer**"
        val historical = MessageHistorySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
            listOf(MessageBlock.Text("body", "answer remains")),
            reportedReasoning = listOf(ReportedReasoning("r", source, 1_200L), ReportedReasoning("empty", "...")))
        val original = message("answer remains").copy(historySegments = listOf(historical))
        val cache = MarkdownProjectionCache()
        var calls = 0
        val parser: (String) -> List<MarkdownBlock> = { calls++; MarkdownParser.parse(it) }
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(MarkdownParser.parse(source), cache.getPrepared(listOf(source), parser)!!.blocks[source])
        assertNotNull(cache.getBlocks("answer remains", parser))
        assertFalse(restoredMarkdownSources(listOf(original)).contains("..."))
        val firstCalls = calls
        prepareRestoredMarkdown(listOf(original), cache, parser)
        assertEquals(firstCalls, calls)
        assertEquals(source, original.historySegments.single().reportedReasoning.first().text)
        assertEquals(1_200L, original.historySegments.single().reportedReasoning.first().elapsedMillis)
    }

    @Test fun runningAndUserReasoningAreNotPrepared() {
        val running = message("stream").copy(status = RunStatus.RUNNING,
            reportedReasoning = listOf(ReportedReasoning("r", "**live summary**", 0L, 0L)))
        val user = message("user").copy(role = Message.USER_ROLE)
        assertFalse(restoredMarkdownSources(listOf(running, user)).contains("**live summary**"))
        assertFalse(restoredMarkdownSources(listOf(running, user)).contains("**not an assistant**"))
    }
    @Test fun aLaterCompositeCacheHitCannotEvictAnEarlierPreparedSource() {
        val cache = MarkdownProjectionCache(maxSourceChars = 3)
        var calls = 0
        val parser: (String) -> List<MarkdownBlock> = { calls++; MarkdownParser.parse(it) }
        cache.put(MarkdownProjection(listOf("b", "x"), mapOf("b" to MarkdownParser.parse("b"), "x" to MarkdownParser.parse("x")), parser))
        prepareRestoredMarkdown(listOf(message("aa"), message("b").copy(id = MessageId("b"))), cache, parser)
        assertNotNull(cache.getPrepared(listOf("aa", "b"), parser))
        assertEquals(1, calls)
    }

    @Test fun displayOnlyStoppedHistoryPreparesActualSegmentsAndReasoningWithoutAuthority() {
        val cache = MarkdownProjectionCache()
        val calls = mutableListOf<String>()
        val parser: (String) -> List<MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        val row = app.daiyu.android.storage.MessageDisplayRow(MessageId("answer"), ConversationId("chat"), RunId("run"),
            Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("unused", "not rendered")), RunStatus.STOPPED, null, null,
            listOf(
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("user"), Message.USER_ROLE,
                    listOf(MessageBlock.Text("user", "not assistant")), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
                    listOf(MessageBlock.Text("a", "**display one**")), null,
                    listOf(ReportedReasoning("r", "**reasoning**", 1_200L))),
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("answer"), Message.ASSISTANT_ROLE,
                    listOf(MessageBlock.Text("b", "display `two`")), null, emptyList())))
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
        prepareRestoredMarkdown(window, cache, parser)
        assertEquals(listOf("**reasoning**", "**display one**", "display `two`"), calls)
        assertNotNull(cache.getPrepared(calls, parser))
        prepareRestoredMarkdown(window, cache, parser)
        assertEquals(3, calls.size)
        val live = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row.copy(status = RunStatus.RUNNING)))
        prepareRestoredMarkdown(live, cache, parser)
        assertEquals(3, calls.size)
    }

}
