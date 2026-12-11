package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IndexedHistorySchedulingTest {
    private val index = ChatHistoryIndex(ConversationId("chat"), (0..2).map {
        ChatHistoryIndex.Row(it.toLong() + 1, "$it", "run", "user", 0, emptyList(), "row-$it")
    })
    private fun row(id: String) = IndexedChatHistory.Content(listOf(ChatTurnUi.User(id, id)), emptyList(),
        emptyMap(), emptyList(), 1024)

    @Test fun slowObsoletePrefetchDoesNotHoldBackNewVisibleRows() = runTest {
        val events = mutableListOf<String>()
        val slow = CompletableDeferred<Unit>()
        val archive = IndexedChatHistory(index) { source ->
            events += "start-${source.id}"
            if (source.id == "2") try { slow.await() } finally { events += "stop-2" }
            row(source.id)
        }
        backgroundScope.launch { archive.hydrate() }
        archive.demand(listOf(0), listOf(2)); runCurrent()
        assertEquals(listOf("start-0", "start-2"), events)
        archive.demand(listOf(1), listOf(0)); runCurrent()
        assertEquals(listOf("start-0", "start-2", "stop-2", "start-1"), events)
        assertNotNull(archive.content(1))
        assertNull(archive.content(2))
        assertFalse(archive.failed(2))
    }

    @Test fun anInFlightRowThatRemainsOnScreenIsNotRestarted() = runTest {
        val started = mutableListOf<String>()
        val slow = CompletableDeferred<Unit>()
        val archive = IndexedChatHistory(index) { source ->
            started += source.id
            if (source.id == "0") slow.await()
            row(source.id)
        }
        backgroundScope.launch { archive.hydrate() }
        archive.demand(listOf(0)); runCurrent()
        archive.demand(listOf(0, 1)); runCurrent()
        assertEquals(listOf("0"), started)
        slow.complete(Unit); runCurrent()
        assertEquals(listOf("0", "1"), started)
        assertNotNull(archive.content(0))
        assertNotNull(archive.content(1))
    }
}
