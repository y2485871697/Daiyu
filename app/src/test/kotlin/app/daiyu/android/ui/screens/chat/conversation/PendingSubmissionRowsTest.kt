package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class PendingSubmissionRowsTest {
    private val owner = WorkStepOwnerUi("chat", "run", "reply")
    private val reply = ChatTurnUi.Assistant("reply", finalText = "one")
    private val preview = ChatSubmissionPreview("draft", "queued", settledUserId = "receipt")

    @Test fun deltasShareOnlyTheFixedPrefixAndPublishFreshReplyAndDraftObjects() {
        val history = List(4096) { ChatTurnUi.User("u$it", "old") }
        val first = StreamingTurns.join(history, history.size, listOf(reply), owner)
        val before = submissionTurns(first, preview) as PendingSubmissionRows
        assertSame(first, before.stream)
        val rows = ChatWindowRows(before)
        assertSame(first.stamp, rows.basis.prefix)
        val observed = ChatWindowRows.Observed(rows.structure).publish(rows)
        val changed = reply.copy(finalText = "two")
        val next = StreamingTurns.join(first, history.size, listOf(changed), owner)
        val after = submissionTurns(next, preview.copy(text = "updated")) as PendingSubmissionRows
        assertSame(next, after.stream)
        val update = ChatWindowRows(after, rows.basis)
        assertSame(rows.basis, update.basis)
        observed.publish(update)
        assertSame(history.first(), observed[0])
        assertSame(changed, observed[history.size])
        assertSame(after.last(), observed[after.lastIndex])
        assertEquals("updated", (observed[after.lastIndex] as ChatTurnUi.User).text)
        assertSame(reply, presentationReply(before))
        assertSame(changed, presentationReply(after))
        assertEquals("queued", before.drafts.single().text)
    }

    @Test fun settlementChecksBothRolesAndPriorDraftsWithoutMixingHistories() {
        val old = ChatTurnUi.User("old", "before", listKey = "same-slot")
        val first = StreamingTurns.join(listOf(old), 1, listOf(reply), owner)
        assertSame(first, submissionTurns(first, preview.copy(settledUserId = "old")))
        assertSame(first, submissionTurns(first, preview.copy(settledUserId = reply.id)))
        val once = submissionTurns(first, preview)
        assertSame(once, submissionTurns(once, preview.copy(settledUserId = "draft")))
        val twice = submissionTurns(once, ChatSubmissionPreview("second")) as PendingSubmissionRows
        assertSame(first, twice.stream)
        assertEquals(listOf("old", "reply", "draft", "second"), twice.map { it.id })
        val replacement = old.copy(id = "receipt", text = "after")
        val other = StreamingTurns.join(listOf(replacement), 1, listOf(reply), owner)
        assertSame(other, submissionTurns(other, preview))
        val fresh = submissionTurns(other, preview.copy(settledUserId = "missing"))
        val rows = ChatWindowRows(once)
        val observed = ChatWindowRows.Observed(rows.structure).publish(rows)
        val update = ChatWindowRows(fresh, rows.basis)
        assertSame(rows.structure, update.structure)
        assertNotSame(rows.basis, update.basis)
        observed.publish(update)
        assertSame(replacement, observed[0])
    }

    @Test fun insertionBeforeAssistantAndEditKeepTheirOriginalOrder() {
        val old = ChatTurnUi.User("old", "before")
        val stream = StreamingTurns.join(listOf(old), 1, listOf(reply), owner)
        val insert = preview.copy(settledAssistantId = reply.id)
        assertEquals(listOf("old", "draft", "reply"), submissionTurns(stream, insert).map { it.id })
        val edit = preview.copy(replaceFromKey = old.listKey)
        assertEquals(listOf("draft"), submissionTurns(stream, edit).map { it.id })
    }

    @Test fun equalTextCannotRetireAnotherReceiptInEitherList() {
        val old = ChatTurnUi.User("old", "queued")
        val fixed = listOf(old)
        val live = StreamingTurns.join(fixed, 1, listOf(reply), owner)
        for (rows in listOf(listOf(old, reply), live)) {
            val updated = submissionTurns(rows, preview)
            assertEquals(listOf("old", "reply", "draft"), updated.map { it.id })
            assertSame(rows, submissionTurns(rows, preview.copy(text = "other", settledUserId = old.id)))
        }
    }
}
