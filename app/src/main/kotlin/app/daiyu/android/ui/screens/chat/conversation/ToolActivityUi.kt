package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ToolDisposition

/** 将工具回执和运行阶段映射为界面上的活动状态。 */
enum class ToolActivityUi(val label: String) {
    PENDING(""), QUEUED("排队中"), PREPARING("准备中"), RUNNING("执行中"), WAITING("等待回答"),
    PAUSING("暂停中"), PAUSED("已暂停"), STOPPING("停止中"), STOPPED("已停止"), INTERRUPTED("已中断"), AWAITING_EXIT("待查询最终退出"),
    OUTPUT_READ("成功"),
    SUCCESS("成功"), FAILED("失败"), UNKNOWN("结果未确认"), NOT_EXECUTED("未执行");

    val inFlight: Boolean get() = this == RUNNING || this == WAITING || this == PAUSING || this == STOPPING

    companion object {
        fun from(state: WorkStepState): ToolActivityUi = when (state) {
            WorkStepState.PENDING -> PENDING
            WorkStepState.AWAITING_EXIT -> AWAITING_EXIT
            WorkStepState.OK -> SUCCESS
            WorkStepState.FAILED -> FAILED
            WorkStepState.UNKNOWN -> UNKNOWN
            WorkStepState.NOT_EXECUTED -> NOT_EXECUTED
        }
    }
}

data class ToolReceiptUi(val state: WorkStepState, val activity: ToolActivityUi = ToolActivityUi.from(state),
    /** Null means the receipt cannot establish dispatch; a returned result can still establish it. */
    val dispatched: Boolean? = when (activity) {
        ToolActivityUi.RUNNING, ToolActivityUi.WAITING, ToolActivityUi.SUCCESS, ToolActivityUi.FAILED,
        ToolActivityUi.AWAITING_EXIT, ToolActivityUi.OUTPUT_READ -> true
        ToolActivityUi.PENDING, ToolActivityUi.QUEUED, ToolActivityUi.NOT_EXECUTED -> false
        else -> null
    },
    val terminalExitCode: Int? = null,
    val restoredDelivery: String? = null,
    val batchPreparationNs: Long? = null,
)

internal fun toolReceiptPresentation(disposition: ToolDisposition, liveOwner: Boolean,
    phase: ExecutionPhase, pauseRequested: Boolean = false,
    stopRequested: Boolean = false, runStatus: RunStatus? = null, activeCall: Boolean = false,
    preparingBatch: Boolean = false, batchPreparationNs: Long? = null): ToolReceiptUi {
    val state = when (disposition) {
        ToolDisposition.SUCCEEDED -> WorkStepState.OK
        ToolDisposition.FAILED -> WorkStepState.FAILED
        ToolDisposition.NOT_EXECUTED -> WorkStepState.NOT_EXECUTED
        ToolDisposition.UNKNOWN -> WorkStepState.UNKNOWN
        ToolDisposition.READY, ToolDisposition.IN_FLIGHT -> if (liveOwner) WorkStepState.PENDING else WorkStepState.UNKNOWN
    }
    val activity = when {
        disposition == ToolDisposition.SUCCEEDED || disposition == ToolDisposition.FAILED ||
            disposition == ToolDisposition.NOT_EXECUTED -> ToolActivityUi.from(state)
        runStatus == RunStatus.STOPPED -> ToolActivityUi.STOPPED
        runStatus == RunStatus.INTERRUPTED -> ToolActivityUi.INTERRUPTED
        liveOwner && stopRequested && (state == WorkStepState.PENDING || activeCall) -> ToolActivityUi.STOPPING
        // This refines the label only. In particular it must never grant dispatch to a queued call.
        preparingBatch && liveOwner && activeCall && phase == ExecutionPhase.TOOL_EXECUTING &&
            state == WorkStepState.PENDING && !pauseRequested -> ToolActivityUi.PREPARING
        disposition in setOf(ToolDisposition.UNKNOWN, ToolDisposition.READY) && liveOwner && activeCall &&
            phase in setOf(ExecutionPhase.TOOL_EXECUTING, ExecutionPhase.WAITING_USER) ->
            if (pauseRequested) ToolActivityUi.PAUSING
            else if (phase == ExecutionPhase.WAITING_USER) ToolActivityUi.WAITING else ToolActivityUi.RUNNING
        state != WorkStepState.PENDING -> ToolActivityUi.from(state)
        phase == ExecutionPhase.TERMINAL || phase == ExecutionPhase.RECONNECTING -> ToolActivityUi.UNKNOWN
        phase == ExecutionPhase.PAUSED -> ToolActivityUi.PAUSED
        pauseRequested -> ToolActivityUi.PAUSING
        phase == ExecutionPhase.WAITING_USER && disposition == ToolDisposition.IN_FLIGHT -> ToolActivityUi.WAITING
        phase == ExecutionPhase.BOUNDARY || phase == ExecutionPhase.IDLE -> ToolActivityUi.PREPARING
        disposition == ToolDisposition.READY -> ToolActivityUi.QUEUED
        else -> ToolActivityUi.RUNNING
    }
    val dispatched = when (disposition) {
        ToolDisposition.IN_FLIGHT, ToolDisposition.SUCCEEDED, ToolDisposition.FAILED -> true
        ToolDisposition.NOT_EXECUTED -> false
        ToolDisposition.READY -> liveOwner && activeCall
        ToolDisposition.UNKNOWN -> true.takeIf { liveOwner && activeCall }
    }
    // A real checkpoint interval can start and end between two UI publications.
    // Only its exact live successor may carry the marker. No dispatch is inferred.
    val start = batchPreparationNs?.takeIf {
        !preparingBatch && liveOwner && activeCall && !stopRequested && !pauseRequested &&
            phase == ExecutionPhase.TOOL_EXECUTING && runStatus == RunStatus.RUNNING &&
            state == WorkStepState.PENDING && activity == ToolActivityUi.RUNNING && dispatched == true
    }
    return ToolReceiptUi(state, activity, dispatched, batchPreparationNs = start)
}
