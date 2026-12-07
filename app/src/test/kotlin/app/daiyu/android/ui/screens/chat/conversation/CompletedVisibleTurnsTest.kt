package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import app.daiyu.android.domain.RunStatus
import org.junit.Assert.*
import org.junit.Test

class CompletedVisibleTurnsTest {
    @Test fun scrollingReadsOnlyVisibleKeysAndKeepsTheExactCompletionGates() {
        val done = ChatTurnUi.Assistant("done", finalText = "displayed")
        val running = ChatTurnUi.Assistant("running", status = RunStatus.RUNNING)
        val pending = ChatTurnUi.Assistant("pending")
        val stale = ChatTurnUi.Assistant("stale", finalText = "latest")
        val data = (0..500).associate { "old-$it" to ChatTurnUi.Assistant("old-$it") } +
            listOf(done, running, pending, stale).associateBy { it.listKey }
        var lookups = 0
        val indexed = object : Map<String, ChatTurnUi.Assistant> by data {
            override val entries: Set<Map.Entry<String, ChatTurnUi.Assistant>> get() = error("No history traversal during scrolling")
            override val values: Collection<ChatTurnUi.Assistant> get() = error("No history traversal during scrolling")
            override fun get(key: String): ChatTurnUi.Assistant? { lookups++; return data[key] }
        }
        val ready = mapOf("done" to done, "running" to running, "stale" to stale.copy(finalText = "old"))
        val revealed = mapOf("done" to done, "running" to running, "pending" to pending, "stale" to stale)
        val visible = setOf<Any>("done", "running", "pending", "stale", "unknown")
        fun eligible(keys: Set<Any>) = completedVisibleTurns(keys, indexed,
            { ready[it.listKey] == it }, { revealed[it.listKey] == it })
        repeat(300) { assertEquals(listOf(done), eligible(visible)) }
        assertEquals(300 * visible.size, lookups)
        assertTrue(eligible(emptySet()).isEmpty())
        assertEquals(300 * visible.size, lookups)
    }

    @Test fun streamingReceiptsDoNotInvalidateAnUnrelatedHistoricalRow() {
        val old = ChatTurnUi.Assistant("old", finalText = "painted")
        val live = ChatTurnUi.Assistant("live", status = RunStatus.RUNNING)
        val oldReceipt = ReplyRowReceipt().apply { ready = old; revealed = old }
        val liveReceipt = ReplyRowReceipt()
        val read = Any()
        val observer = SnapshotStateObserver { it() }
        var invalidations = 0
        val onChanged: (Any) -> Unit = { invalidations++ }
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            observer.observeReads(read, onChanged) {
                assertEquals(old, oldReceipt.ready)
                assertEquals(old, oldReceipt.revealed)
            }
            repeat(100) { i ->
                liveReceipt.ready = live.copy(finalText = "stream $i")
                liveReceipt.revealed = liveReceipt.ready
                Snapshot.sendApplyNotifications()
            }
            assertEquals(0, invalidations)
            oldReceipt.revealed = null
            Snapshot.sendApplyNotifications()
            assertEquals("Disposal still revokes the exact row's receipt", 1, invalidations)
        } finally {
            observer.stop()
            observer.clear()
        }
    }
}
