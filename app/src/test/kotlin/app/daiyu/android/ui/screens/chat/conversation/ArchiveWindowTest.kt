package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.MarkdownSourceCoordinates
import org.junit.Assert.*
import org.junit.Test

class ArchiveWindowTest {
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
