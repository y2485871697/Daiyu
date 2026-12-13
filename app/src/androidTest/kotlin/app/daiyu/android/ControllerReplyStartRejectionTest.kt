package app.daiyu.android

import android.test.InstrumentationTestCase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.MessageActionSnapshot
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicReference

/** The preparation/SQLite worker stays live; only the first reply slice is rejected. */
@Suppress("DEPRECATION")
class ControllerReplyStartRejectionTest : InstrumentationTestCase() {
    private lateinit var fixture: RunControlFixture
    private val controller get() = fixture.controller

    override fun setUp() {
        super.setUp()
        fixture = RunControlFixture(instrumentation.targetContext)
        awaitControl("controller ready") { controller.ready }
        assertNull(controller.problem)
        val worker = ChatController::class.java.getDeclaredField("runExecutor").apply { isAccessible = true }
            .get(controller) as ExecutorService
        worker.shutdown()
    }

    override fun tearDown() {
        try { fixture.close() } finally { super.tearDown() }
    }

    fun testCommittedTextKeepsAcceptedReceiptWhenReplyCannotStart() {
        val text = "  committed text\n "
        val ticket = ChatController.TextSendTicket()
        val receipt = AtomicReference<ChatController.TextSendResult>()
        fixture.database.draft(text)
        controlMain {
            assertTrue(controller.sendText(null, 1, 1, text, ticket) { receipt.set(it) })
        }
        awaitControl("text receipt delivered") { receipt.get() != null }
        val result = receipt.get()
        assertTrue("expected accepted text receipt, got $result", result is ChatController.TextSendResult.Accepted)
        val accepted = result as ChatController.TextSendResult.Accepted
        assertSame(accepted, controller.textSendState()?.result)
        assertEquals(ChatController.TextSendOwner(null, 1, 1), accepted.owner)
        assertEquals("", fixture.database.draft())
        assertEquals(accepted.conversation.id, fixture.database.conversations().single().id)
        val (user, assistant) = assertCommittedTurn(accepted.conversation.id, text)
        assertEquals(user.id.value, accepted.userId)
        assertEquals(assistant.id, accepted.assistant?.id)
        assertNull(controller.localSendFailure(null))
        controlMain { controller.acknowledgeTextSend(ticket) }
        assertNull(controller.textSendState())
    }

    fun testCommittedEditKeepsAcceptedReceiptWhenReplyCannotStart() {
        val conversation = fixture.database.create("default")
        val original = Message(MessageId("original-user"), conversation.id, RunId("original-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("body", "original text")), RunStatus.COMPLETED)
        val oldReply = original.copy(id = MessageId("old-reply"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", "old reply")), status = RunStatus.RUNNING)
        fixture.database.send(original, oldReply)
        fixture.database.save(oldReply.copy(status = RunStatus.COMPLETED))
        fixture.database.draft(conversation.id, "unrelated draft")
        val snapshot = AtomicReference<MessageActionSnapshot?>()
        controlMain {
            assertTrue(controller.loadMessageActionSnapshot(conversation.id) { snapshot.set(it) })
        }
        awaitControl("edit target loaded") { snapshot.get() != null }
        val target = checkNotNull(snapshot.get()).targets.getValue(original.id.value)
        val receipt = AtomicReference<MessageActionResult>()
        val text = "edited text"
        controlMain {
            assertTrue(controller.messageAction(MessageAction.SAVE_EDIT, target, replacementText = text) { receipt.set(it) })
        }
        awaitControl("edit receipt delivered") { receipt.get() != null }
        val result = receipt.get()
        assertTrue("expected edit receipt, got $result", result is MessageActionResult.Regenerated)
        val accepted = result as MessageActionResult.Regenerated
        assertEquals(RegenerationSendOutcome.ACCEPTED, accepted.outcome)
        assertEquals(conversation.id, accepted.conversation.id)
        val (_, assistant) = assertCommittedTurn(conversation.id, text)
        assertFalse(oldReply.runId == assistant.runId)
        assertEquals("unrelated draft", fixture.database.conversations().single().draft)
        assertNull(controller.localSendFailure(conversation.id))
    }

    private fun assertCommittedTurn(owner: ConversationId, text: String): Pair<Message, Message> {
        awaitControl("rejected reply's run cleaned up") { controller.activeRunOwners().isEmpty() }
        val rows = fixture.database.messages(owner).map { it.second }
        assertEquals(2, rows.size)
        val user = rows.single { it.role == Message.USER_ROLE }
        val assistant = rows.single { it.role == Message.ASSISTANT_ROLE }
        assertEquals(text, user.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(user.runId, assistant.runId)
        val failure = checkNotNull(controller.activeFor(owner))
        assertEquals(assistant.id, failure.id)
        assertEquals(assistant.runId, failure.runId)
        assertEquals(RunStatus.INTERRUPTED, failure.status)
        assertEquals("回复未能启动；消息已保存，未自动重发", failure.error)
        assertEquals(failure.error, controller.problem)
        assertEquals("model must never open", 0, fixture.opens.get())
        return user to assistant
    }
}
