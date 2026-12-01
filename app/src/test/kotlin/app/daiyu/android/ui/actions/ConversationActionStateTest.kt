package app.daiyu.android.ui.actions

import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.runtime.SupplementAdmission
import org.junit.Assert.*
import org.junit.Test

class ConversationActionStateTest {
    private val message = MessageId("supplement")
    private val editor = SupplementEditor("conversation-A", 3, 7, "original text")

    @Test fun exportCapturesOriginalConversationAndConsumesOnlyOnce() {
        val selection = ConversationExportSelection()
        selection.begin(listOf("conversation-A"))
        assertEquals(listOf("conversation-A"), selection.pendingConversationIds)
        assertThrows(IllegalStateException::class.java) { selection.begin(listOf("conversation-B")) }
        assertEquals(listOf("conversation-A"), selection.take())
        assertNull(selection.take())
    }
    @Test fun restoredExportKeepsFrozenIdAndCancelledPickerReleasesIt() {
        val selection = ConversationExportSelection(listOf("conversation-A"))
        assertEquals(listOf("conversation-A"), selection.take())
        selection.begin(listOf("conversation-B"))
        assertEquals(listOf("conversation-B"), selection.take())
        assertNull(selection.pendingConversationIds)
    }
    @Test fun blankExportDoesNotCreatePendingSelection() {
        val selection = ConversationExportSelection()
        assertThrows(IllegalArgumentException::class.java) { selection.begin(listOf(" ")) }
        assertNull(selection.pendingConversationIds)
    }
    @Test fun batchSelectionIsFrozenDeduplicatedAndConsumedOnce() {
        val ids = mutableListOf("conversation-A", "conversation-B", "conversation-A")
        val selection = ConversationExportSelection()
        selection.begin(ids)
        ids.clear(); ids.add("conversation-C")
        assertEquals(listOf("conversation-A", "conversation-B"), selection.pendingConversationIds)
        val restored = ConversationExportSelection(selection.pendingConversationIds)
        assertEquals(listOf("conversation-A", "conversation-B"), restored.take())
        assertNull(restored.take())
    }
    @Test fun emptyAndOversizedSelectionsCannotBecomeFullExports() {
        val selection = ConversationExportSelection()
        assertThrows(IllegalArgumentException::class.java) { selection.begin(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { selection.begin(List(1001) { "id-$it" }) }
        assertNull(selection.pendingConversationIds)
    }
    @Test fun queuedAdmissionRetainsDraftUntilMatchingAcceptedReceipt() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor)!!
        assertSame(ticket, state.pending)
        assertNull(state.begin(MessageId("duplicate"), editor))
        assertTrue(state.finish(ticket, SupplementAdmission.Accepted(message), editor))
        assertNull(state.pending)
    }
    @Test fun retainedReceiptSurvivesUiDetachAndIsConsumedOnlyOnce() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor)!!
        state.receive(SupplementAdmission.Accepted(MessageId("other")))
        assertNull(state.receipt)
        state.receive(SupplementAdmission.Accepted(message))
        assertSame(ticket, state.receipt!!.first)
        assertNull(state.begin(MessageId("duplicate"), editor))
        state.receive(SupplementAdmission.Rejected(message))
        assertEquals(SupplementAdmission.Accepted(message), state.receipt!!.second)
        assertTrue(state.finish(ticket, state.receipt!!.second, editor))
        assertNull(state.receipt); assertNull(state.pending)
    }
    @Test fun rejectionAndUnknownReleasePendingWithoutConsumingDraft() {
        for (result in listOf(SupplementAdmission.Rejected(message), SupplementAdmission.Unconfirmed(message))) {
            val state = PausedSupplementDraft()
            val ticket = state.begin(message, editor)!!
            assertFalse(state.finish(ticket, result, editor))
            assertNull(state.pending)
        }
    }
    @Test fun editingEvenBackToSameTextDoesNotConsumeNewDraft() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor)!!
        assertFalse(state.finish(ticket, SupplementAdmission.Accepted(message), editor.copy(revision = 9)))
        assertNull(state.pending)
    }
    @Test fun selectionRoundTripDoesNotConsumeAnotherEditorGeneration() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor)!!
        assertFalse(state.finish(ticket, SupplementAdmission.Accepted(message), editor.copy(generation = 5)))
    }
    @Test fun switchingConversationOrChangingTextPreservesVisibleDraft() {
        for (current in listOf(editor.copy(conversationId = "conversation-B"), editor.copy(text = "new text"))) {
            val state = PausedSupplementDraft()
            val ticket = state.begin(message, editor)!!
            assertFalse(state.finish(ticket, SupplementAdmission.Accepted(message), current))
        }
    }
    @Test fun wrongMessageReceiptCannotReleaseCurrentAdmission() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor)!!
        assertFalse(state.finish(ticket, SupplementAdmission.Accepted(MessageId("other")), editor))
        assertSame(ticket, state.pending)
        assertTrue(state.finish(ticket, SupplementAdmission.Accepted(message), editor))
    }
    @Test fun repeatedReceiptCannotConsumeLaterAdmission() {
        val state = PausedSupplementDraft()
        val old = state.begin(message, editor)!!
        assertTrue(state.finish(old, SupplementAdmission.Accepted(message), editor))
        val next = state.begin(MessageId("next"), editor)!!
        assertFalse(state.finish(old, SupplementAdmission.Accepted(message), editor))
        assertSame(next, state.pending)
    }
    @Test fun emptyOrUnownedDraftNeverEnqueues() {
        val state = PausedSupplementDraft()
        assertNull(state.begin(message, editor.copy(text = " \n")))
        assertNull(state.begin(message, editor.copy(conversationId = null)))
        assertNull(state.pending)
    }
    @Test fun durableQueueReceiptIsIdentityBoundOnceAndAllowsMediaOnlyDraft() {
        val state = PausedSupplementDraft()
        val ticket = state.begin(message, editor.copy(text = ""), allowEmpty = true)!!
        state.receiveQueued(MessageId("another"), true)
        assertNull(state.queuedReceipt)
        state.receiveQueued(message, true)
        state.receiveQueued(message, false)
        assertEquals(ticket to true, state.queuedReceipt)
        assertNull(state.receipt)
        state.finishQueued(ticket)
        assertNull(state.pending); assertNull(state.queuedReceipt)
        val next = state.begin(MessageId("next"), editor)!!
        state.receiveQueued(message, true)
        state.finishQueued(ticket)
        assertSame(next, state.pending); assertNull(state.queuedReceipt)
        state.receiveQueued(next.messageId, false)
        assertEquals(next to false, state.queuedReceipt)
        state.finishQueued(next)
        assertNull(state.pending)
        assertNull(state.begin(message, editor.copy(conversationId = null, text = ""), allowEmpty = true))
    }

}
