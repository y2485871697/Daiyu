package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class MarkdownProjectionTest {
    @Test fun reopenedInkUsesOnlyTheCompatibleReceivedPrefixEvenWhenMoreArrives() = runBlocking {
        val received = MarkdownTypingSource("body", "已收到的正文。")
        val next = received.copy(text = received.text + "刚到的后缀。")
        val newBlock = MarkdownTypingSource("new-block", "新段落。")
        fun part(source: MarkdownTypingSource) = MarkdownTypingPart(source, source.text.length)
        val parsed = projectMarkdown(listOf(received.text))
        val floors = reopenedMarkdownInk(listOf(received), parsed, listOf(part(next), part(newBlock)))
        assertEquals(mapOf(received.id to received.text.length), floors)
        assertEquals(0, reopenedMarkdownInk(listOf(received), parsed, listOf(part(next.copy(text = "正文已经换了"))))[received.id])
        assertTrue(reopenedMarkdownInk(emptyList(), parsed, listOf(part(next))).isEmpty())
        val state = MarkdownTypingState(emptyList())
        val before = requireNotNull(state.update(listOf(part(received)), 0, streaming = true, terminal = false))
        assertEquals(0, state.visible(before))
        val after = requireNotNull(state.update(listOf(part(next), part(newBlock)), 0, streaming = true,
            terminal = false, reopenedPrefix = floors.getValue(received.id)))
        assertEquals(received.text.length, state.visible(after))
        assertTrue(state.visible(after) < after.total)
    }

    @Test fun restoredInkDoesNotPublishSyntheticGlyphFeedbackOrRewindExistingInk() {
        val source = MarkdownTypingSource("body", "甲乙丙丁")
        val ink = MarkdownInk(1, source)
        var pulses = 0
        ink.onGlyphDrawn = { pulses += it }
        ink.restorePrefix(3)
        ink.restorePrefix(2)
        assertEquals(3.0, ink.position, 0.0)
        assertEquals(3, ink.feedbackFrontier)
        assertFalse(ink.hasPaintedGlyph)
        assertEquals(0, pulses)
        ink.reportDraw(0, 3, MarkdownTextBoundaries(source.text))
        assertEquals(0, pulses)
    }

    @Test fun unchangedSourcesReuseThePreviousAstEvenWhenTheWholeProjectionExceedsTheCacheBudget() = runBlocking {
        val calls = mutableListOf<String>()
        val parser: (String) -> List<app.daiyu.android.MarkdownBlock> = { calls += it; MarkdownParser.parse(it) }
        val cache = MarkdownProjectionCache(maxSourceChars = 2, memory = testMarkdownWindow())
        val first = projectMarkdown(listOf("AAAA", "BBB"), parser, cache)
        val next = projectMarkdown(listOf("AAAA", "BBBx"), parser, cache, first)
        assertEquals(1, calls.count { it == "AAAA" })
        assertSame(first.blocks["AAAA"], next.blocks["AAAA"])
        assertEquals(MarkdownParser.parse("BBBx"), next.blocks["BBBx"])
        val unmapped = projectMarkdown(listOf("AAAA", "BBBxy"), parser, cache, next, listOf(null, null))
        assertSame(next.blocks["AAAA"], unmapped.blocks["AAAA"])
        assertEquals(1, calls.count { it == "AAAA" })

        val window = app.daiyu.android.MarkdownSourceWindow("**fixed**", 0, 9)
        val a = projectMarkdown(listOf(window.source, "tail"), parser, cache, windows = listOf(window, null))
        val b = projectMarkdown(listOf(window.source, "tail extended"), parser, cache, a, listOf(window, null))
        assertSame(a.blocksAt(0), b.blocksAt(0))
        assertSame(a.displayTextAt(0), b.displayTextAt(0))
        val changed = window.copy(source = window.source + " changed")
        projectMarkdown(listOf(window.source, "tail extended"), parser, cache, b, listOf(changed, null))
        assertTrue("same visible range, different source must reparse", changed.source in calls)

        val background = BackgroundMarkdown()
        val input = listOf(MarkdownTypingSource("part", "A".repeat(100)))
        val one = background.project("a", input, parser)
        assertSame(one, background.project("a", input, parser))
        val terminal = background.project("a", input, defaultMarkdownParser)
        assertNotSame(one, terminal)
        assertSame(defaultMarkdownParser, terminal.parser)
        assertSame(one, background.project("a", input, parser))
    }

    @Test fun newMixedSourcesDoNotCancelAnAcceptedSnapshot() = runBlocking {
        val requests = Channel<List<String>>(Channel.UNLIMITED)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val published = Channel<MarkdownProjection>(Channel.UNLIMITED)
        val parser: (String) -> List<app.daiyu.android.MarkdownBlock> = { source ->
            if (source == "first") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            MarkdownParser.parse(source)
        }
        val job = launch { collectMarkdownProjections(requests.receiveAsFlow(), parser) { published.trySend(it) } }
        try {
            requests.send(listOf("first"))
            withTimeout(5_000) { while (entered.count != 0L) yield() }
            requests.send(listOf("first", "second"))
            requests.send(listOf("first", "second", "third"))
            yield(); release.countDown()
            assertEquals(listOf("first"), withTimeout(5_000) { published.receive() }.sources)
            var latest = withTimeout(5_000) { published.receive() }
            while (latest.sources.size < 3) latest = withTimeout(5_000) { published.receive() }
            assertEquals(listOf("first", "second", "third"), latest.sources)
        } finally { release.countDown(); requests.close(); job.cancelAndJoin() }
    }

    @Test fun sameTextTerminalParseCannotReuseProvisionalCacheEntries() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        for (source in listOf("正文\n-", "**未闭合", "`code")) {
            val pending = projectMarkdown(listOf(source), streamingMarkdownParser, cache)
            assertEquals(MarkdownParser.parseStreaming(source), pending.blocks.getValue(source))
            assertNull(cache.get(listOf(source), defaultMarkdownParser))
            assertNull(cache.getPrepared(listOf(source), defaultMarkdownParser))
            val terminal = projectMarkdown(listOf(source), defaultMarkdownParser, cache, pending)
            assertEquals(MarkdownParser.parse(source), terminal.blocks.getValue(source))
            assertNotEquals(pending.blocks.getValue(source), terminal.blocks.getValue(source))
            assertSame(pending.blocks.getValue(source), cache.get(listOf(source), streamingMarkdownParser)!!.blocks.getValue(source))
        }
    }

    @Test fun finalWarmCacheCannotReplaceTheStreamingAstForIdenticalText() = runBlocking {
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val source = "**未闭合"
        val terminal = projectMarkdown(listOf(source), defaultMarkdownParser, cache)
        val pending = projectMarkdown(listOf(source), streamingMarkdownParser, cache)
        assertNotSame(terminal, pending)
        assertEquals(MarkdownParser.parseStreaming(source), pending.blocks.getValue(source))
        assertSame(terminal.blocks.getValue(source), projectMarkdown(listOf(source), defaultMarkdownParser, cache).blocks.getValue(source))
    }

    @Test fun appendedPendingBodyRetainsThePublishedSourceAndAstTogether() {
        val source = "First **paragraph**.\n\nSecond paragraph."
        val blocks = MarkdownParser.parse(source)
        val published = markdownBodySnapshot(source, blocks, null)!!
        val appended = source + "\n\nThird paragraph."
        assertSame(published, markdownBodySnapshot(appended, null, published))
        assertEquals(source, published.text)
        assertSame(blocks, published.blocks)
        val completed = markdownBodySnapshot(appended, MarkdownParser.parse(appended), published)!!
        assertEquals(appended, completed.text)
        assertEquals(MarkdownParser.parse(appended), completed.blocks)
    }

    @Test fun initialReplacedTruncatedOrClearedBodiesNeverBorrowOldMarkdown() {
        val published = MarkdownBodySnapshot("**published**", MarkdownParser.parse("**published**"))
        assertNull(markdownBodySnapshot("initial", null, null))
        for (source in listOf("**replacement**", "**pub", "")) {
            assertNull(markdownBodySnapshot(source, null, published))
        }
        val empty = markdownBodySnapshot("", emptyList(), published)!!
        assertEquals("", empty.text)
        assertTrue(empty.blocks.isEmpty())
        assertNull(markdownBodySnapshot("next", null, null))
    }

    @Test fun parsesOffCallerThreadAndRetainsSourceIdentityAndSyntax() = runBlocking {
        val caller = Thread.currentThread()
        val seen = mutableListOf<String>()
        val sources = listOf("## heading", "```kotlin\nval x = 1\n```", "## heading")
        val parser = { source: String ->
            assertNotSame(caller, Thread.currentThread())
            seen += source
            MarkdownParser.parse(source)
        }
        val result = projectMarkdown(sources, parser)
        assertEquals(sources, result.sources)
        assertSame(parser, result.parser)
        assertEquals(sources.distinct(), seen)
        sources.forEach { assertEquals(MarkdownParser.parse(it), result.blocks[it]) }
    }

    @Test fun cancelledQueuedSnapshotsNeverParseAndLatestStillCompletes() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val parser = { source: String ->
            seen += source
            if (source == "old") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            MarkdownParser.parse(source)
        }
        val old = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(listOf("old"), parser) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val obsolete = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(listOf("obsolete"), parser) }
            obsolete.cancel()
            val latest = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(listOf("**latest**"), parser) }
            release.countDown()
            obsolete.join()
            assertEquals(listOf("**latest**"), latest.await().sources)
            assertEquals(listOf("old", "**latest**"), seen)
            assertEquals(listOf("old"), old.await().sources)
        } finally { release.countDown(); old.cancelAndJoin() }
    }

    @Test fun shortColdProjectionCompletesWhileUnrelatedBulkParseIsBlocked() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bulk = "x".repeat(INTERACTIVE_MARKDOWN_CHARS.toInt() + 1)
        val source = "Cold **answer**."
        val parser = { text: String ->
            if (text == bulk) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            MarkdownParser.parse(text)
        }
        val cache = MarkdownProjectionCache(memory = testMarkdownWindow())
        val old = async(start = CoroutineStart.UNDISPATCHED) { projectMarkdown(listOf(bulk), parser, cache) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val latest = kotlinx.coroutines.withTimeout(2_000) { projectMarkdown(listOf(source), parser, cache) }
            assertEquals(1L, release.count)
            assertEquals(listOf(source), latest.sources)
            assertEquals(MarkdownParser.parse(source), latest.blocks[source])
        } finally { release.countDown(); old.cancelAndJoin() }
    }

    @Test fun emptyMixedBodyDoesNotInvokeParser() = runBlocking {
        val result = projectMarkdown(emptyList(), parser = { error("no text") })
        assertTrue(result.blocks.isEmpty())
    }
    @Test fun streamingAppendsPublishTheRunningSnapshotAndOnlyTheLatestPendingOne() = runBlocking {
        withTimeout(5_000) {
            val requests = Channel<List<String>>(Channel.UNLIMITED)
            val entered = Channel<String>(Channel.UNLIMITED)
            val published = Channel<MarkdownProjection>(Channel.UNLIMITED)
            val release = CountDownLatch(1)
            val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
            val parser = { text: String ->
                seen += text
                if (text == "first") {
                    entered.trySend(text)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                MarkdownParser.parse(text)
            }
            val job = launch {
                collectMarkdownProjections(requests.receiveAsFlow(), parser, MarkdownProjectionCache(memory = testMarkdownWindow())) { published.trySend(it) }
            }
            try {
                requests.send(listOf("first"))
                assertEquals("first", entered.receive())
                repeat(200) { requests.send(listOf("first" + "x".repeat(it + 1))) }
                yield()
                release.countDown()
                val first = published.receive()
                assertEquals(listOf("first"), first.sources)
                assertEquals(MarkdownParser.parse("first"), first.blocks["first"])
                val latest = published.receive()
                assertEquals(listOf("first" + "x".repeat(200)), latest.sources)
                assertEquals(2, seen.size)
                // Keep the request stream open: progress must not wait for generation to finish.
                requests.send(listOf("first" + "x".repeat(201)))
                assertEquals(listOf("first" + "x".repeat(201)), published.receive().sources)
                requests.close()
                job.join()
            } finally { release.countDown(); job.cancelAndJoin(); requests.close() }
        }
    }

    @Test fun replacementCancelsTheOldSnapshotWithoutPublishingItsLateCompletion() = runBlocking {
        withTimeout(5_000) {
            val requests = Channel<List<String>>(Channel.UNLIMITED)
            val entered = Channel<Unit>(Channel.UNLIMITED)
            val published = Channel<MarkdownProjection>(Channel.UNLIMITED)
            val release = CountDownLatch(1)
            val parser = { text: String ->
                if (text == "old") {
                    entered.trySend(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                MarkdownParser.parse(text)
            }
            val job = launch {
                collectMarkdownProjections(requests.receiveAsFlow(), parser, MarkdownProjectionCache(memory = testMarkdownWindow())) { published.trySend(it) }
            }
            try {
                requests.send(listOf("old")); entered.receive()
                requests.send(listOf("replacement")); yield()
                release.countDown()
                assertEquals(listOf("replacement"), published.receive().sources)
                requests.close(); job.join()
                assertTrue(published.tryReceive().isFailure)
            } finally { release.countDown(); job.cancelAndJoin(); requests.close() }
        }
    }

    @Test fun appendCompatibilityRejectsReplacementDeletionAndReordering() {
        assertTrue(isMarkdownAppend(listOf("first", "second"), listOf("first", "second appended")))
        assertFalse(isMarkdownAppend(listOf("first", "second"), listOf("second", "first")))
        assertFalse(isMarkdownAppend(listOf("first", "second"), listOf("first")))
        assertFalse(isMarkdownAppend(listOf("first"), listOf("replacement")))
        assertTrue(isMarkdownAppend(listOf("first"), listOf("first", "new part")))
    }

}
