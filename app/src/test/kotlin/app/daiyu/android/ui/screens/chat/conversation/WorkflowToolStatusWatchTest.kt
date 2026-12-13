package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowToolStatusWatchTest {
    @Test fun successLabelCanFlashWithoutLosingTheSuccessIcon() {
        val watch = WorkflowToolStatusWatch()
        val mount = Any()
        assertNull(watch.observe(1, "a", mount, WorkStepState.PENDING, ToolActivityUi.RUNNING))
        assertNull(watch.observe(1, "a", mount, WorkStepState.OK, ToolActivityUi.SUCCESS))
        assertNull(watch.observe(1, "a", mount, WorkStepState.OK, ToolActivityUi.OUTPUT_READ))
        val lost = checkNotNull(watch.observe(1, "a", mount, WorkStepState.OK, ToolActivityUi.PAUSED))
        assertEquals(WorkStepState.OK, lost.after.state)
        assertEquals(ToolActivityUi.OUTPUT_READ, lost.before.activity)
        assertEquals(ToolActivityUi.PAUSED, lost.after.activity)
        assertFalse(lost.remounted)
        assertNull(watch.observe(1, "a", mount, WorkStepState.OK, ToolActivityUi.PAUSED))
        val recovered = checkNotNull(watch.observe(1, "a", mount, WorkStepState.OK, ToolActivityUi.SUCCESS))
        assertEquals(lost.row, recovered.row)
        assertTrue(recovered.after.successfulLabel)
    }

    @Test fun remountKeepsOccurrenceBaselineButOtherKeysAndEpochsDoNot() {
        val watch = WorkflowToolStatusWatch()
        assertNull(watch.observe(1, "a", Any(), WorkStepState.OK, ToolActivityUi.SUCCESS))
        assertNull(watch.observe(1, "b", Any(), WorkStepState.PENDING, ToolActivityUi.RUNNING))
        val lost = checkNotNull(watch.observe(1, "a", Any(), WorkStepState.PENDING, ToolActivityUi.SUCCESS))
        assertTrue(lost.remounted)
        assertEquals(WorkStepState.PENDING, lost.after.state)
        assertTrue(lost.after.successfulLabel)
        assertNull(watch.observe(2, "a", Any(), WorkStepState.PENDING, ToolActivityUi.RUNNING))
    }

    @Test fun historyIsBoundedAndRecentRowsKeepTheirBaseline() {
        val watch = WorkflowToolStatusWatch()
        val mount = Any()
        repeat(257) { watch.observe(1, it.toString(), mount, WorkStepState.OK, ToolActivityUi.SUCCESS) }
        assertNull(watch.observe(1, "0", mount, WorkStepState.PENDING, ToolActivityUi.RUNNING))
        assertEquals(WorkStepState.OK,
            watch.observe(1, "256", mount, WorkStepState.PENDING, ToolActivityUi.RUNNING)?.before?.state)
    }
}
