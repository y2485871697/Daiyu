package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import app.daiyu.android.domain.RunStatus
import org.junit.Assert.*
import org.junit.Test

class CompletedVisibleTurnsTest {
    @Test fun changedReplyShapeRejectsBeforeReadingTheToolHistoryButSameShapeStillChecksContent() {
        var comparisons = 0
        fun work(detail: String) = WorkProcessUi(object : AbstractList<WorkSegmentUi>() {
            override val size = 1
            override fun get(index: Int) = WorkSegmentUi(steps = listOf(WorkStepUi("id", "tool", detail)))
            override fun equals(other: Any?): Boolean { comparisons++; return super.equals(other) }
        }, "done")
        val first = ChatTurnUi.Assistant("same", workProcess = work("old"), finalText = "a")
        val copy = first.copy(workProcess = work("old"))
        val receipt = ReplyRowReceipt().apply { ready = first; revealed = first }
        assertFalse(receipt.readyFor(copy.copy(finalText = "ab")))
        assertFalse(receipt.readyFor(copy.copy(status = RunStatus.RUNNING)))
        assertFalse(receipt.readyFor(copy.copy(content = listOf(MessageContentUi.Text("part", "a")))))
        assertEquals(0, comparisons)
        repeat(20) { assertTrue(receipt.readyFor(copy)); assertTrue(receipt.revealedFor(copy)) }
        assertEquals(1, comparisons)
        assertFalse(receipt.readyFor(copy.copy(workProcess = work("new"))))
        assertFalse(receipt.readyFor(copy.copy(finalText = "b")))
    }

    @Test fun backgroundClosureReusesOnlyTheSameOrderedPairAndReadsTheLatestOwner() {
        var comparisons = 0
        fun steps(detail: String) = object : AbstractList<MessageContentUi>() {
            override val size = 1
            override fun get(index: Int) = MessageContentUi.Tool(WorkStepUi("id", "tool", detail))
            override fun equals(other: Any?): Boolean { comparisons++; return super.equals(other) }
        }
        val scope = WorkflowVisualScope(false)
        val first = steps("old")
        val equal = steps("old")
        val changed = steps("new")
        scope.closeInBackground("row", first)
        val before = comparisons
        repeat(20) { assertTrue(scope.backgroundClosed("row", equal)) }
        assertEquals(before + 1, comparisons)
        assertFalse(scope.backgroundClosed("another", equal))
        repeat(20) { assertFalse(scope.backgroundClosed("row", changed)) }
        assertEquals(before + 2, comparisons)
        scope.closeInBackground("row", changed)
        assertTrue(scope.backgroundClosed("row", changed))
        assertFalse(scope.backgroundClosed("row", first))
    }

    @Test fun sectionProjectionKeysNeverTraverseOrHashTheSectionTree() {
        val nested = object : AbstractList<AssistantWorkflowContent>() {
            override val size = 1
            override fun get(index: Int): AssistantWorkflowContent = error("visited history")
            override fun hashCode(): Int = error("hashed history")
        }
        val original = AssistantWorkflowContent(null, emptyList(), emptyList(), sections = nested)
        val key = WorkflowSnapshotKey(original)
        assertEquals(key, WorkflowSnapshotKey(original))
        assertEquals(key.hashCode(), WorkflowSnapshotKey(original).hashCode())
        assertNotEquals(key, WorkflowSnapshotKey(original.copy()))
        assertNotEquals(key, WorkflowSnapshotKey(original.copy(sections = emptyList())))
    }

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
