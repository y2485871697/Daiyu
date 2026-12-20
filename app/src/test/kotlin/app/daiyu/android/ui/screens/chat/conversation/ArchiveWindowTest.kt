package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ArchiveWindowTest {
    @Test fun virtualRowsKeepExactAddressesAndReloadAfterEviction() = runBlocking {
        val index = ChatHistoryIndex(ConversationId("c"), List(100) { i ->
            ChatHistoryIndex.Row(i.toLong(), "m$i", "run", "user", 1, emptyList(), "m$i", mediaCandidate = false)
        })
        val reads = mutableListOf<String>()
        fun load(row: ChatHistoryIndex.Row): IndexedChatHistory.Content {
            reads.add(row.id)
            return IndexedChatHistory.Content(listOf(ChatTurnUi.User(row.id, "text:${row.id}")),
                emptyList(), mapOf(row.id to "text:${row.id}"), emptyList(), 5L * 1024 * 1024)
        }
        var preview: IndexedChatHistory? = null
        val full = IndexedChatHistory.prepare(index, 100, {}, load = ::load, loadCold = ::load,
            onPreview = { preview = it }, detail = { _, _ -> error("not expanded") })
        assertEquals(4, reads.size)
        assertSame(preview!!.content(0), full.content(96))
        assertEquals(100, full.prefixSize(100L))
        val slice = full.visibleSuffix(7)
        assertFalse(slice.ready(0))
        slice.pin(0)
        try {
            slice.demand(0)
            assertTrue(full.ready(7))
            assertSame(full.content(7), slice.content(0))
            assertEquals("text:m7", slice.copyText("m7"))
            assertNull(slice.findTurn("m2"))
        } finally { slice.unpin(0) }
        assertNull(full.content(7))
        assertEquals("m7", full.resolveTurn("m7")?.id)
        assertEquals(2, reads.count { it == "m7" })
        assertNull(full.content(7))
    }

    @Test fun speculativeWorkStaysBoundedAndReversesPriority() {
        val up = archiveLookahead(40, 46, 58, 100)
        val down = archiveLookahead(40, 46, 28, 100)
        assertEquals(39, up.first()); assertEquals(47, down.first())
        for (list in listOf(up, down)) {
            assertTrue(39 in list && 47 in list && list.size <= 24)
            assertTrue(list.none { it in 40..46 })
        }
        assertTrue(archiveLookahead(0, 3, 6, 4).isEmpty())
    }
}
