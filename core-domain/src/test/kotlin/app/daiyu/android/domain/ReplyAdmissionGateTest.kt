package app.daiyu.android.domain

import app.daiyu.android.domain.runtime.ReplyAdmissionGate
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReplyAdmissionGateTest {
    private val answer = Message(MessageId("answer"), ConversationId("conversation"), RunId("run"),
        Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("body", "shown")), RunStatus.RUNNING)

    @Test fun toolTimeoutDoesNotForgeDrawOrConsumeReplacement() {
        val gate = ReplyAdmissionGate()
        val owner = Any()
        gate.surface(owner, answer.conversationId)
        val times = ReplyAdmissionGate.ToolFrameTimes()
        gate.toolFrameTimes = times
        val first = gate.publish(answer)
        assertFalse(gate.awaitToolFrame(first, 1) { false })
        assertTrue(gate.pending())
        val next = gate.publish(answer)
        assertFalse(gate.awaitToolFrame(first) { false })
        assertFalse(gate.awaitToolFrame(next) { true })
        assertTrue(gate.complete(next))
        assertTrue(gate.awaitToolFrame(next) { false })
        val last = gate.publish(answer)
        gate.detach(owner)
        assertFalse(gate.awaitToolFrame(last) { false })
        // Only the timeout and the already-complete revision matched the surface.
        val snapshot = times.snapshot()
        assertEquals(2L, snapshot[0])
        assertEquals(1L, snapshot[1])
        assertTrue(snapshot[2] > 0L)
        gate.toolFrameTimes = null
        gate.surface(owner, answer.conversationId)
        assertFalse(gate.awaitToolFrame(gate.publish(answer), 0) { false })
        assertArrayEquals(snapshot, times.snapshot())
    }
    @Test fun queuedUserRequiresASeparateClosedWorkflowReceiptEvenAfterInkReceipt() {
        val gate = ReplyAdmissionGate().apply { surface(Any(), answer.conversationId) }
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "read", "{}"), "result")
        val message = answer.copy(blocks = answer.blocks + tool)
        gate.publish(message)
        val ink = checkNotNull(gate.target())
        assertTrue(gate.complete(ink.revision))
        assertTrue(gate.requireWorkflowClosure(message))
        val closure = checkNotNull(gate.target())
        assertTrue(closure.closeWorkflow)
        assertFalse(gate.complete(ink.revision))
        assertFalse(gate.requireWorkflowClosure(message))
        assertTrue(gate.complete(closure.revision))
        assertFalse(gate.requireWorkflowClosure(message))
        assertFalse(gate.pending())
    }

    @Test fun receiptsBindExactSourceAndRevisionNotStatusOrToolResult() {
        val gate = ReplyAdmissionGate()
        gate.surface(Any(), answer.conversationId)
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "read", "{}"))
        val message = answer.copy(blocks = answer.blocks + tool)
        gate.publish(message)
        val first = checkNotNull(gate.target())
        assertTrue(first.matches(message.copy(status = RunStatus.COMPLETED,
            blocks = answer.blocks + tool.copy(result = "done"))))
        assertFalse(first.matches(message.copy(blocks = listOf(MessageBlock.Text("body", "new")) + tool)))
        assertFalse(first.matches(message.copy(runId = RunId("other"))))
        assertFalse(first.matches(message.copy(conversationId = ConversationId("other"))))
        gate.publish(message)
        assertFalse(gate.complete(first.revision))
        assertTrue(gate.pending(answer.conversationId))
        assertTrue(gate.complete(checkNotNull(gate.target()).revision))
        assertFalse(gate.pending())
        assertNotNull(gate.displayTarget())
        gate.supersede()
        assertNull(gate.displayTarget())
    }

    @Test fun surfaceSwitchBackgroundAndOldOwnerDetachNeverRearmOrReleaseNewReceipt() {
        val gate = ReplyAdmissionGate()
        gate.publish(answer)
        assertFalse(gate.pending())
        val old = Any(); val owner = Any()
        gate.surface(old, answer.conversationId)
        assertFalse(gate.pending())
        gate.publish(answer)
        gate.surface(owner, answer.conversationId)
        gate.detach(old)
        assertTrue(gate.pending())
        gate.surface(owner, ConversationId("other"))
        assertFalse(gate.pending())
        gate.surface(owner, answer.conversationId)
        assertFalse(gate.pending())
        gate.publish(answer)
        gate.detach(owner)
        assertFalse(gate.pending())
        gate.surface(owner, answer.conversationId)
        assertFalse(gate.pending())
        gate.publish(answer)
        gate.supersede()
        assertFalse(gate.pending())
    }

    @Test fun cancellationIsObservedEvenWithoutNotificationAndEmptyRepliesDoNotWait() {
        val gate = ReplyAdmissionGate()
        gate.surface(Any(), answer.conversationId)
        gate.publish(answer.copy(blocks = emptyList()))
        assertFalse(gate.pending())
        gate.publish(answer)
        val entered = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val task = FutureTask {
            entered.countDown()
            gate.awaitReady(answer.conversationId, cancelled::get)
        }
        val thread = Thread(task).apply { isDaemon = true; start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        cancelled.set(true)
        task.get(5, TimeUnit.SECONDS)
        thread.join(1000)
        assertFalse(thread.isAlive)
        assertTrue(gate.pending())
    }

    @Test fun aReceiptWakesTheWaiterAndWithdrawalDoesNotNeedAReceipt() {
        val gate = ReplyAdmissionGate()
        gate.surface(Any(), answer.conversationId)
        gate.publish(answer)
        val entered = CountDownLatch(1)
        val task = FutureTask {
            gate.awaitReady(answer.conversationId, { false }, needed = { entered.countDown(); true })
        }
        Thread(task).apply { isDaemon = true; start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        gate.complete(checkNotNull(gate.target()).revision)
        task.get(5, TimeUnit.SECONDS)
        gate.publish(answer)
        gate.awaitReady(answer.conversationId, { false }, needed = { false })
        assertTrue(gate.pending())
    }
}
