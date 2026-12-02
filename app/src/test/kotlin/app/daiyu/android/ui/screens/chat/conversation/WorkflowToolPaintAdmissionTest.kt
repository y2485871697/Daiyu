package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class WorkflowToolPaintAdmissionTest {
    @Test fun restoredOwnerSeedsOnlyItsExistingCardsAndAdmitsLaterArrivals() {
        val owners = WorkflowVisualAdmissions(setOf("reply"))
        val scope = owners.scope("reply", baseline = false)
        scope.seedToolPaint { listOf("history") }
        assertFalse(scope.awaitsToolPaint("history"))
        scope.seedToolPaint { error("A later snapshot cannot replace the initial baseline") }
        assertTrue(scope.awaitsToolPaint("new"))
        scope.toolPainted("new")
        assertSame(scope, owners.scope("reply", baseline = false))
        assertFalse(owners.scope("reply", baseline = false).awaitsToolPaint("new"))
        assertTrue(scope.awaitsToolPaint("next"))
    }

    @Test fun emptyRestoredOwnerCanReceiveItsFirstToolWithoutReplayingReplyEntrances() {
        val scope = WorkflowVisualAdmissions(setOf("reply")).scope("reply", baseline = true)
        scope.seedToolPaint { emptyList() }
        assertTrue(scope.awaitsToolPaint("first-tool"))
        assertFalse(scope.claimReplyEntrance(ReplyEntrancePart.FirstWorkflow))
    }

    @Test fun acceptedSendKeepsItsFirstCardsLiveEvenInInitialLayout() {
        val scope = WorkflowVisualAdmissions(setOf("reply"), sentReplyKey = "reply")
            .scope("reply", baseline = true)
        scope.seedToolPaint { error("A newly accepted reply must not seed received tools as history") }
        assertTrue(scope.awaitsToolPaint("first-tool"))
        scope.toolPainted("first-tool")
        assertFalse(scope.awaitsToolPaint("first-tool"))
    }

    @Test fun ownerReplacementCannotReuseAnotherOwnersPaintReceipt() {
        val owners = WorkflowVisualAdmissions(emptySet())
        owners.scope("old", baseline = false).toolPainted("shared-id")
        assertTrue(owners.scope("new", baseline = false).awaitsToolPaint("shared-id"))
        owners.retain(setOf("new"))
        assertTrue(owners.scope("old", baseline = false).awaitsToolPaint("shared-id"))
    }
}
