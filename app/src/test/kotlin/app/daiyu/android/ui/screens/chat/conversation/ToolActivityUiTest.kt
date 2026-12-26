package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.*
import app.daiyu.android.ui.RetainedToolOutcomes
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ExecutionState
import app.daiyu.android.domain.runtime.ToolDisposition
import org.junit.Assert.*
import org.junit.Test

class ToolActivityUiTest {
    @Test fun onlyTheRunningSuccessorOfAnActiveBatchCarriesItsEntrance() {
        val phase = ExecutionPhase.TOOL_EXECUTING
        for (disposition in ToolDisposition.entries) for (active in listOf(true, false)) {
            fun projected(owner: Boolean = true, pause: Boolean = false, stop: Boolean = false,
                preparing: Boolean = false, status: RunStatus = RunStatus.RUNNING, start: Long? = 201L) =
                toolReceiptPresentation(disposition, owner, phase, pause, stop, status, active, preparing, start)
            val eligible = active && (disposition == ToolDisposition.READY || disposition == ToolDisposition.IN_FLIGHT)
            assertEquals(if (eligible) 201L else null, projected().batchPreparationNs)
            assertEquals(projected(start = null), projected().copy(batchPreparationNs = null))
            assertNull(projected(owner = false).batchPreparationNs)
            assertNull(projected(pause = true).batchPreparationNs)
            assertNull(projected(stop = true).batchPreparationNs)
            assertNull(projected(preparing = true).batchPreparationNs)
            assertNull(projected(status = RunStatus.INTERRUPTED).batchPreparationNs)
        }
        val attached = AppliedWorkflowTimeline()
        assertFalse(attached.covers(201L))
        attached.applied(200L)
        assertFalse(attached.covers(null))
        assertFalse(attached.covers(200L))
        assertTrue(attached.covers(201L))
        attached.applied(210L)
        assertFalse(attached.covers(201L))
    }

    @Test fun staleOwnersCannotBecomeRunningPausedOrWaiting() {
        for (phase in ExecutionPhase.entries) for (disposition in listOf(ToolDisposition.READY, ToolDisposition.IN_FLIGHT)) {
            assertEquals(ToolReceiptUi(WorkStepState.UNKNOWN, ToolActivityUi.UNKNOWN, disposition == ToolDisposition.IN_FLIGHT), toolReceiptPresentation(disposition, false, phase, true))
        }
    }
    @Test fun livePhasesArePresentationOnly() {
        assertEquals(ToolActivityUi.QUEUED, toolReceiptPresentation(ToolDisposition.READY, true, ExecutionPhase.TOOL_EXECUTING).activity)
        assertEquals(ToolActivityUi.PREPARING, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.BOUNDARY).activity)
        assertEquals(ToolActivityUi.WAITING, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.WAITING_USER).activity)
        assertEquals(ToolActivityUi.PAUSING, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.TOOL_EXECUTING, true).activity)
        assertEquals(ToolActivityUi.PAUSED, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.PAUSED, true).activity)
    }
    @Test fun runStopLabelsNeverChangeToolReceiptsAndFinalReceiptsWin() {
        for ((status, expected) in listOf(RunStatus.STOPPED to ToolActivityUi.STOPPED, RunStatus.INTERRUPTED to ToolActivityUi.INTERRUPTED)) {
            val value = toolReceiptPresentation(ToolDisposition.UNKNOWN, false, ExecutionPhase.TERMINAL, runStatus = status)
            assertEquals(WorkStepState.UNKNOWN, value.state); assertEquals(expected, value.activity)
            assertEquals(ToolActivityUi.SUCCESS, toolReceiptPresentation(ToolDisposition.SUCCEEDED, false, ExecutionPhase.TERMINAL, runStatus = status).activity)
            assertEquals(ToolActivityUi.FAILED, toolReceiptPresentation(ToolDisposition.FAILED, false, ExecutionPhase.TERMINAL, runStatus = status).activity)
        }
        assertEquals(ToolActivityUi.STOPPING, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.TOOL_EXECUTING, stopRequested = true).activity)
        assertEquals(ToolActivityUi.UNKNOWN, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, false, ExecutionPhase.TOOL_EXECUTING, stopRequested = true).activity)
        assertEquals(ToolActivityUi.UNKNOWN, toolReceiptPresentation(ToolDisposition.IN_FLIGHT, true, ExecutionPhase.TERMINAL).activity)
    }
    @Test fun exactActiveCallDoesNotRemainQueuedWhenTheWorkerSnapshotStillSaysReady() {
        val running = toolReceiptPresentation(ToolDisposition.READY, true, ExecutionPhase.TOOL_EXECUTING, activeCall = true)
        assertEquals(WorkStepState.PENDING, running.state)
        assertEquals(ToolActivityUi.RUNNING, running.activity)
        assertEquals(ToolActivityUi.QUEUED, toolReceiptPresentation(ToolDisposition.READY, true,
            ExecutionPhase.TOOL_EXECUTING, activeCall = false).activity)
    }
    @Test fun activeUnknownReceiptKeepsRunningUntilItsFinalReceiptArrives() {
        assertEquals(ToolActivityUi.RUNNING, toolReceiptPresentation(ToolDisposition.UNKNOWN, true,
            ExecutionPhase.TOOL_EXECUTING, activeCall = true).activity)
        assertEquals(ToolActivityUi.PAUSING, toolReceiptPresentation(ToolDisposition.UNKNOWN, true,
            ExecutionPhase.TOOL_EXECUTING, pauseRequested = true, activeCall = true).activity)
        for (disposition in listOf(ToolDisposition.SUCCEEDED, ToolDisposition.FAILED, ToolDisposition.NOT_EXECUTED)) {
            assertEquals(ToolActivityUi.from(when (disposition) {
                ToolDisposition.SUCCEEDED -> WorkStepState.OK
                ToolDisposition.FAILED -> WorkStepState.FAILED
                else -> WorkStepState.NOT_EXECUTED
            }), toolReceiptPresentation(disposition, true, ExecutionPhase.TOOL_EXECUTING, activeCall = true).activity)
        }
    }
    @Test fun activeQuestionCanWaitWithoutInventingAConfirmedReceipt() {
        val ui = toolReceiptPresentation(ToolDisposition.UNKNOWN, true, ExecutionPhase.WAITING_USER, activeCall = true)
        assertEquals(ToolActivityUi.WAITING, ui.activity); assertEquals(WorkStepState.UNKNOWN, ui.state)
    }
    @Test fun activityRequiresBothTheExactLiveCallAndExecutingPhase() {
        for (phase in ExecutionPhase.entries) {
            assertEquals(ToolActivityUi.UNKNOWN, toolReceiptPresentation(ToolDisposition.UNKNOWN, false,
                phase, activeCall = true).activity)
            assertEquals(ToolActivityUi.UNKNOWN, toolReceiptPresentation(ToolDisposition.UNKNOWN, true,
                phase, activeCall = false).activity)
            if (phase !in setOf(ExecutionPhase.TOOL_EXECUTING, ExecutionPhase.WAITING_USER)) assertEquals(ToolActivityUi.UNKNOWN,
                toolReceiptPresentation(ToolDisposition.UNKNOWN, true, phase, activeCall = true).activity)
        }
    }
    @Test fun allDisplayStatesHaveAnEvidenceBasedPath() {
        val seen = WorkStepState.entries.map { ToolActivityUi.from(it) }.toMutableSet()
        for (phase in ExecutionPhase.entries) for (disposition in ToolDisposition.entries) for (pause in listOf(false, true)) {
            seen += toolReceiptPresentation(disposition, true, phase, pause).activity
            seen += toolReceiptPresentation(disposition, true, phase, pause, stopRequested = true).activity
            seen += toolReceiptPresentation(disposition, false, phase, runStatus = RunStatus.STOPPED).activity
            seen += toolReceiptPresentation(disposition, false, phase, runStatus = RunStatus.INTERRUPTED).activity
        }
        val message = Message(MessageId("message"), ConversationId("conversation"), RunId("run"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val returned = MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "search_apps", "{}"), "returned")
        seen += RetainedToolOutcomes.pendingProjection(message, returned)!!.activity
        val read = MessageBlock.Tool(ToolInvocation(ToolCallId("read"), "terminal_read", "{}"),
            """{"ok":true,"execution":"executed","state":"exited","exit_code":2}""")
        val turn = ChatTurnMapper.map(listOf(message.copy(blocks = listOf(read), status = RunStatus.COMPLETED)))
            .single() as ChatTurnUi.Assistant
        val readStep = turn.workProcess!!.segments.flatMap { it.steps }.single()
        assertEquals("成功", readStep.displayActivity.label)
        assertFalse(readStep.displayActivity.inFlight)
        seen += readStep.displayActivity
        assertEquals(ToolActivityUi.entries.toSet(), seen)
    }
    @Test fun unknownAndFinalReceiptsCannotBePromotedByTheLivePhase() {
        for (phase in ExecutionPhase.entries) {
            assertEquals(WorkStepState.UNKNOWN, toolReceiptPresentation(ToolDisposition.UNKNOWN, true, phase).state)
            assertEquals(WorkStepState.NOT_EXECUTED, toolReceiptPresentation(ToolDisposition.NOT_EXECUTED, true, phase).state)
            assertEquals(ToolActivityUi.SUCCESS, toolReceiptPresentation(ToolDisposition.SUCCEEDED, true, phase).activity)
            assertEquals(ToolActivityUi.FAILED, toolReceiptPresentation(ToolDisposition.FAILED, true, phase).activity)
        }
    }

    @Test fun batchLabelCannotCreateDispatchOrReplaceAResult() {
        for (disposition in ToolDisposition.entries) for (owner in listOf(true, false))
            for (active in listOf(true, false)) for (phase in ExecutionPhase.entries)
                for (pause in listOf(true, false)) for (stop in listOf(true, false)) {
                    val original = toolReceiptPresentation(disposition, owner, phase, pause, stop,
                        RunStatus.RUNNING, active)
                    val preparing = toolReceiptPresentation(disposition, owner, phase, pause, stop,
                        RunStatus.RUNNING, active, preparingBatch = true)
                    val eligible = disposition in listOf(ToolDisposition.READY, ToolDisposition.IN_FLIGHT) &&
                        owner && active && phase == ExecutionPhase.TOOL_EXECUTING && !pause && !stop
                    assertEquals(if (eligible) original.copy(activity = ToolActivityUi.PREPARING) else original, preparing)
                }
        fun call(name: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(name), name, "{}"))
        val file = call("read_text_file")
        val waiting = call("search_apps")
        val shell = call("terminal_exec")
        val message = Message(MessageId("m"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            listOf(file, waiting, shell), RunStatus.RUNNING)
        val preparing = ExecutionState(ExecutionPhase.TOOL_EXECUTING,
            activeToolCalls = setOf(file.invocation.id, shell.invocation.id), preparingBatch = true)
        fun visible(state: ExecutionState): List<WorkStepUi> {
            val turn = ChatTurnMapper.map(listOf(message), toolReceipt = { row, block ->
                RetainedToolOutcomes.pendingProjection(row, block, state)
            }).single() as ChatTurnUi.Assistant
            return turn.workflowContent().withResolvedTerminalCards().steps.filterIsInstance<MessageContentUi.Tool>().map { it.step }
        }
        val shown = visible(preparing).single()
        assertEquals(file.invocation.id.value, shown.id)
        assertEquals(ToolActivityUi.PREPARING, shown.displayActivity)
        assertFalse(shown.awaitingDispatch)
        val running = visible(preparing.copy(preparingBatch = false)).single()
        val marked = visible(preparing.copy(preparingBatch = false, batchPreparationNs = 123L)).single()
        assertEquals(running.copy(batchPreparationNs = 123L), marked)
        assertEquals(shown.renderKey, running.renderKey)
        assertEquals(ToolActivityUi.RUNNING, running.displayActivity)
        assertNull(RetainedToolOutcomes.pendingProjection(message, waiting, preparing))
        assertEquals(ToolReceiptUi(WorkStepState.UNKNOWN, ToolActivityUi.UNKNOWN),
            RetainedToolOutcomes.pendingProjection(message, file.copy(result = "returned"), preparing))
    }
}
