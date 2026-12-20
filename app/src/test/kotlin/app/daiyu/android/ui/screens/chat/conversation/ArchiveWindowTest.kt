package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.MarkdownSourceCoordinates
import app.daiyu.android.MarkdownParser
import app.daiyu.android.assistants.AssistantReplyIdentity
import app.daiyu.android.timeline.TimelineAnchor
import org.junit.Assert.*
import org.junit.Test

class ArchiveWindowTest {
    @Test fun fullArchivePoolStillSharesLateRowCopiesWithoutAliasingAnotherText() {
        val pool = ArchiveSources()
        fun content(text: String) = IndexedChatHistory.Content(listOf(ChatTurnUi.User("u", text)),
            emptyList(), mapOf("key" to String(text.toCharArray())), emptyList(), 128L)
        repeat(8192) { pool.share(content("unique archive body #$it")) }
        for (suffix in listOf("Aa", "BB")) {
            val source = "late physical row " + suffix
            val shared = pool.share(content(source))
            assertSame(source, (shared.turns.single() as ChatTurnUi.User).text)
            assertSame(source, shared.copyText.getValue("key"))
        }
    }

    @Test fun shiftedRefreshStillProvesEveryRowAndOnlyReusesExactSnapshots() {
        val id = ConversationId("refresh")
        val rows = List(5) { ChatHistoryIndex.Row(it.toLong(), "m$it", "r", "assistant", 1, emptyList(), "k$it") }
        val reads = mutableListOf<String>()
        val parsed = mutableListOf<String>()
        fun prepare(index: List<ChatHistoryIndex.Row>, prior: IndexedChatHistory? = null) = IndexedChatHistory.prepare(
            ChatHistoryIndex(id, index), index.size, {}, previous = prior, load = { row ->
                reads.add(row.id)
                val body = if (prior != null && row.seq == 2L) "changed" else row.id
                val turn = ChatTurnUi.Assistant(row.id, finalText = body)
                IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf(row.key to body), emptyList(), 42L)
            }, prepareMarkdown = {
                parsed.add(it.turns.single().id)
                PreparedHistoryMarkdown(it.turns) {}
            }, detail = { _, _ -> error("unexpected detail") })
        val before = prepare(rows)
        reads.clear(); parsed.clear()
        val after = prepare(listOf(rows[1], rows[2], rows[3].copy(revision = 2), rows[4]), before)
        assertEquals(listOf("m1", "m2", "m3", "m4"), reads)
        assertEquals(listOf("m2", "m3"), parsed)
        assertSame(before.content(1), after.content(0))
        assertSame(before.markdown(4), after.markdown(3))
        assertNotSame(before.markdown(2), after.markdown(1))
        assertNotSame(before.content(3), after.content(2))
        assertEquals("m2", before.copyText("k2"))
        assertEquals("changed", after.copyText("k2"))
    }

    @Test fun settledWindowsShareOnlyTheWholeAstAndKeepIndependentAdmission() {
        val source = "**甲乙**\r\n\r\n第二段🪶"
        val whole = MarkdownSourceWindow(source, 0, source.length)
        val cut = whole.copy(start = 2, end = 3)
        val ordinary = MessageContentUi.Text("plain", source)
        val windowed = MessageContentUi.Text("mapped", cut.displaySource(), cut)
        val sharing = ArchiveSources()
        fun prepare(vararg items: MessageContentUi.Text) = PreparedHistoryMarkdown(
            listOf(ChatTurnUi.Assistant("a", content = items.toList())), sharing) {}
        val both = prepare(ordinary, windowed)
        val ast = both.projection(listOf(source), emptyList())!!.blocksAt(0)
        assertEquals(MarkdownParser.parse(source), ast)
        assertSame(ast, both.projection(listOf(source), listOf(whole))!!.blocksAt(0))
        val cuts = both.projection(List(2) { cut.displaySource() }, listOf(cut, cut))!!
        assertEquals(MarkdownParser.parseDocument(source).window(2, 3), cuts.blocksAt(0))
        assertSame(cuts.blocksAt(0), cuts.blocksAt(1))
        val plain = prepare(ordinary)
        assertSame(ast, plain.projection(listOf(source), emptyList())!!.blocksAt(0))
        assertNull(plain.projection(listOf(source), listOf(whole)))
        assertNull(prepare(windowed).projection(listOf(source), emptyList()))
        assertNull(both.projection(listOf(source), listOf(whole.copy(streaming = true))))
    }

    @Test fun sameAvatarSpellingDoesNotMergeTheReplyIdentityOrCopyKey() {
        val sharing = ArchiveSources()
        fun reply(id: String, name: String, png: String): AssistantReplyIdentity {
            val identity = AssistantReplyIdentity(id, name, String(png.toCharArray()))
            val turn = ChatTurnUi.Assistant(id, assistantIdentity = identity, finalText = name)
            val row = IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf("alias:$id" to name), emptyList(), 80L)
            val result = sharing.share(PreparedHistoryCodec.decode(PreparedHistoryCodec.encode(row)))
            assertEquals(row, result)
            return (result.turns.single() as ChatTurnUi.Assistant).assistantIdentity!!
        }
        val png = "Aa".repeat(128)
        val first = reply("a", "before", png)
        val second = reply("b", "after", png)
        assertSame(first.avatarPng, second.avatarPng)
        assertNotEquals(first, second)
        assertNotEquals(first.avatarPng, reply("a", "before", "BB".repeat(128)).avatarPng)
    }

    @Test fun lookupPreservesFramedKeysOwnerAndPerSourceOccurrences() {
        val id = ConversationId("c:1")
        val row = ChatHistoryIndex.Row(1, "owner", "r:1", "assistant", 1,
            listOf("a", "aa", "a", "aa"), "physical")
        fun key(source: String, ordinal: Int) = TimelineAnchor(id.value, row.run, source, ordinal).listKey
        val archive = IndexedChatHistory.prepare(ChatHistoryIndex(id, listOf(row)), 1, {}, load = {
            IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 1L)
        }, detail = { _, _ -> error("unexpected detail") })
        val request = ChatScrollRequest(1L, messageId = "a", segmentIndex = 1, ownerMessageId = "owner")
        assertEquals(0, archive.target(request, 1))
        assertEquals(-1, archive.target(request.copy(segmentIndex = 2), 1))
        assertEquals(0, archive.target(request.copy(listKey = key("aa", 1)), 1))
        assertEquals(-1, archive.target(request.copy(listKey = key("aa", 2)), 1))
        assertEquals(-1, archive.target(request.copy(ownerMessageId = "wrong"), 1))
        assertEquals(-1, archive.target(request.copy(listKey = row.key), 1))
        assertEquals(0, archive.target(request.copy(listKey = row.key, viewportOffsetPx = 0), 1))
        assertEquals(-1, archive.target(request, 0))
    }

    @Test fun equalDisplayMapsShareButDifferentOmissionsKeepTheirOwnBoundaries() {
        val sharing = ArchiveSources()
        fun cut(offsets: List<Int>): MarkdownSourceWindow {
            val map = MarkdownSourceCoordinates.from(offsets, 3)
            val window = MarkdownSourceWindow("xyz", 1, 3, coordinates = map)
            val item = MessageContentUi.Text("body", window.displaySource(), window)
            val turn = ChatTurnUi.Assistant("m", finalContent = listOf(item))
            val raw = IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 80L)
            val decoded = PreparedHistoryCodec.decode(PreparedHistoryCodec.encode(raw))
            val shared = sharing.share(decoded)
            return (shared.turns.single() as ChatTurnUi.Assistant).finalContent.single().markdownWindow!!
        }
        val first = cut(listOf(0, 0, 1, 2, 3))
        val equal = cut(listOf(0, 0, 1, 2, 3))
        val other = cut(listOf(0, 1, 2, 2, 3))
        assertSame(first.coordinates, equal.coordinates)
        assertNotSame(first.coordinates, other.coordinates)
        assertEquals("xy", first.displaySource())
        assertEquals("y", other.displaySource())
    }

    @Test fun distantRowsAndExactMarkdownAreAvailableOnFirstAccessInEitherDirection() {
        val index = ChatHistoryIndex(ConversationId("c"), List(100) { i ->
            ChatHistoryIndex.Row(i.toLong(), "m$i", "run", "assistant", 1, emptyList(), "m$i")
        })
        val reads = mutableListOf<String>()
        val sharing = ArchiveSources()
        var preview: IndexedChatHistory? = null
        fun body(id: String) = "**$id**\n\n" + "完整的归档正文".repeat(100) + "\n\n结束 $id"
        val full = IndexedChatHistory.prepare(index, 100, {}, load = { row ->
            reads.add(row.id)
            val text = body(row.id)
            val reply = ChatTurnUi.Assistant(row.id, finalText = text,
                finalContent = listOf(MessageContentUi.Text("body", text)))
            sharing.share(IndexedChatHistory.Content(listOf(reply), emptyList(),
                mapOf(row.id to text), emptyList(), 5L * 1024 * 1024))
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns, sharing) {} },
            onPreview = { preview = it; assertEquals(4, reads.size) }, detail = { _, _ -> error("not expanded") })
        assertSame(preview!!.content(0), full.content(96))
        assertEquals(100, full.prefixSize(100L))
        assertEquals(100, reads.size)
        val slice = full.visibleSuffix(7)
        assertSame(full.content(7), slice.content(0))
        assertNull(slice.findTurn("m2"))
        val before = reads.toList()
        for (i in listOf(0, 99, 2, 93, 7) + (99 downTo 0) + (0..99)) {
            val key = "m$i"
            val source = body(key)
            assertEquals(source, (full.content(i)!!.turns.single() as ChatTurnUi.Assistant).finalText)
            assertNotNull(full.markdown(i)!!.projection(listOf(source), emptyList())?.blocksAt(0))
            assertEquals(source, full.copyText(key))
            assertEquals(key, full.findTurn(key)?.id)
        }
        assertEquals(before, reads)
    }

    @Test fun decodedCopiesShareOnlyEqualValuesAndKeepToolOccurrencesDistinct() {
        fun fresh() = String("整段可复制的不可变消息正文".repeat(64).toCharArray())
        val first = WorkStepUi("same", "工具", "完成", renderKey = "step-0")
        val second = first.copy(renderKey = "step-1")
        val turn = ChatTurnUi.Assistant("message", finalText = fresh(),
            finalContent = listOf(MessageContentUi.Text("body", fresh())),
            content = listOf(MessageContentUi.Tool(first), MessageContentUi.Tool(second)),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(first.copy(), second.copy()))), "已完成"))
        val row = IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf("message" to fresh()), emptyList(), 4096L)
        val original = PreparedHistoryCodec.decode(PreparedHistoryCodec.encode(row))
        val sharing = ArchiveSources()
        val result = sharing.share(original)
        assertEquals(original, result)
        val reply = result.turns.single() as ChatTurnUi.Assistant
        assertSame(reply.finalText, result.copyText.getValue("message"))
        assertSame(reply.finalText, reply.finalContent.single().text)
        val steps = reply.workProcess!!.segments.single().steps
        assertSame((reply.content.first() as MessageContentUi.Tool).step, steps.first())
        assertNotSame(steps.first(), steps.last())
        assertEquals(second, result.turns.archivedToolDetail("step-1"))
        assertTrue(sharing.sharedChars > 0)
    }

    @Test fun equalHashIsNotEqualityAndWindowCoordinatesStayIndependent() {
        val sharing = ArchiveSources()
        val a = "Aa".repeat(32)
        val b = "BB".repeat(32)
        assertEquals(a.hashCode(), b.hashCode())
        fun item(text: String) = sharing.share(IndexedChatHistory.Content(listOf(ChatTurnUi.User("m", text)),
            emptyList(), mapOf("m" to text), emptyList(), 100L))
        assertEquals(a, item(a).copyText["m"])
        assertEquals(b, item(b).copyText["m"])
        val source = "前半部分文字和后半部分文字，不能跨分段串用"
        fun cut(start: Int, end: Int): MarkdownSourceWindow {
            val part = MessageContentUi.Text("t", source.substring(start, end),
                MarkdownSourceWindow(String(source.toCharArray()), start, end))
            val raw = ChatTurnUi.Assistant("m", finalContent = listOf(part))
            return (sharing.share(IndexedChatHistory.Content(listOf(raw), emptyList(), emptyMap(), emptyList(), 80L))
                .turns.single() as ChatTurnUi.Assistant).finalContent.single().markdownWindow!!
        }
        val left = cut(0, 6)
        val right = cut(6, source.length)
        assertSame(left.source, right.source)
        assertEquals(source, left.displaySource() + right.displaySource())
    }
}
