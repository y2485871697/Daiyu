package app.daiyu.android.domain.tools

import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.PendingToolCheckpoint
import app.daiyu.android.domain.runtime.RunExecutionOwner

sealed interface DispatchOutcome {
    data class NotExecuted(val code: String, val pathChange: TerminalPathChange? = null) : DispatchOutcome
    data class Confirmed(val payload: String, val isError: Boolean, val replayed: Boolean = false) : DispatchOutcome
    /** This call or an equivalent earlier call may already have taken effect. */
    data class Unknown(val code: String) : DispatchOutcome
}
data class ToolDispatchResult(val callId: ToolCallId, val outcome: DispatchOutcome)

class ToolDispatcher(
    private val catalog: ToolCatalog,
    private val session: SessionCapabilities,
    private val ledger: ToolLedger
) {
    /** 收齐模型整批调用并确认协议成功结束后调用。 */
    fun dispatch(
        task: TaskAuthorization,
        batch: List<ToolInvocation>,
        cancelled: () -> Boolean = { false }
    ): List<ToolDispatchResult> = (dispatchInternal(task, batch, null, cancelled, allowBarrier = false) as ReceiptBatchStart.Completed).receipts

    fun dispatchOwned(
        task: TaskAuthorization,
        batch: List<ToolInvocation>,
        owner: RunExecutionOwner,
        cancelled: () -> Boolean = { false }
    ): List<ToolDispatchResult> = (dispatchInternal(task, batch, owner, cancelled, allowBarrier = false) as ReceiptBatchStart.Completed).receipts

    fun start(task: TaskAuthorization, batch: List<ToolInvocation>, owner: RunExecutionOwner,
        cancelled: () -> Boolean = { false }): ReceiptBatchStart =
        dispatchInternal(task, batch, owner, cancelled, allowBarrier = true)

    private fun dispatchInternal(
        task: TaskAuthorization,
        batch: List<ToolInvocation>,
        owner: RunExecutionOwner?,
        cancelled: () -> Boolean,
        allowBarrier: Boolean
    ): ReceiptBatchStart {
        val invocations = batch.toList()
        fun rejected(code: String) = ReceiptBatchStart.Completed(invocations.map { ToolDispatchResult(it.id, DispatchOutcome.NotExecuted(code)) })
        if (invocations.isEmpty()) return ReceiptBatchStart.Completed(emptyList())
        if (invocations.size > 64) return rejected("batch_too_large")
        if (task.sessionId != session.sessionId) return rejected("task_session_mismatch")
        if (owner != null && task.taskId != owner.runId.value) return rejected("tool_run_owner_mismatch")
        if (invocations.map { it.id }.distinct().size != invocations.size) return rejected("duplicate_call_id")
        val definitions = invocations.map { catalog.find(it.name) ?: return rejected("unknown_tool") }
        if (invocations.size != 1 && definitions.any { it.first.effect == ToolEffect.USER_BARRIER })
            return rejected("ask_user_batch_barrier")
        if (definitions.any { it.first.effect == ToolEffect.USER_BARRIER && it.first.name != "ask_user" })
            return rejected("effect_contract_violation")
        if (!allowBarrier && definitions.any { it.first.effect == ToolEffect.USER_BARRIER })
            return rejected("user_barrier_requires_start")
        // Every definition, argument and authorization is checked before the first execution/reservation.
        val plans = mutableListOf<PreparedTool>()
        val requests = mutableListOf<LedgerRequest>()
        val parsed = mutableListOf<ToolArguments>()
        for ((index, invocation) in invocations.withIndex()) {
            val (definition, tool) = definitions[index]
            if (definition.capability !in session.enabled) return rejected("capability_disabled")
            val arguments = try { definition.schema.parse(invocation.arguments) }
                catch (_: RuntimeException) { return rejected("invalid_arguments") }
            val plan = try {
                if (tool is CallScopedTool) tool.prepareForCall(arguments, invocation.id) else tool.prepare(arguments)
            }
                catch (rejectedInput: ToolInputRejected) { return rejected(rejectedInput.reason.code) }
                catch (_: Exception) { return rejected("preparation_failed") }
            if (plan.requiresContext && owner == null) return rejected("tool_execution_context_required")
            if ((definition.effect == ToolEffect.USER_BARRIER) != plan.isUserBarrier)
                return rejected("effect_contract_violation")
            if ((definition.effect == ToolEffect.WRITE) != (plan.writeEffect != null))
                return rejected("effect_contract_violation")
            if (plan.writeEffect != null && plan.writeEffect !in task.allowedWrites && plan.approveWrite == null)
                return rejected("task_write_not_authorized")
            plans.add(plan)
            parsed.add(arguments)
        }
        for ((index, invocation) in invocations.withIndex()) {
            val definition = definitions[index].first
            val plan = try { plans[index].forReservation() }
                catch (_: Exception) { return rejected("preparation_refresh_failed") }
            if (plan.requiresContext && owner == null) return rejected("tool_execution_context_required")
            if ((definition.effect == ToolEffect.USER_BARRIER) != plan.isUserBarrier ||
                (definition.effect == ToolEffect.WRITE) != (plan.writeEffect != null))
                return rejected("effect_contract_violation")
            if (plan.writeEffect != null && plan.writeEffect !in task.allowedWrites && plan.approveWrite == null)
                return rejected("task_write_not_authorized")
            plans[index] = plan
            requests.add(LedgerRequest(invocation.id.value, invocationKey(invocation, definition, parsed[index]), plan.writeEffect?.key(), plan.repeatConfirmed))
        }
        val effects = requests.mapNotNull { it.effectKey }
        if (effects.distinct().size != effects.size) return rejected("duplicate_batch_effect")
        val contexts = invocations.map { call -> owner?.let { ToolExecutionContext(it, call, task, cancelled) } }
        // Admission covers both fresh execution and receipt replay, before ANY ledger access.
        for ((index, plan) in plans.withIndex()) {
            val denial = try { plan.admit(contexts[index]) }
                catch (_: Exception) { return rejected("context_admission_failed") }
            if (denial != null) return rejected(denial.code)
        }
        if (cancelled()) return rejected("cancelled_before_execution")
        val reservation = try { ledger.reserve(session.sessionId, task.taskId, requests) }
            catch (_: Exception) { return rejected("ledger_unavailable") }
        if (reservation is Reservation.Rejected) return ReceiptBatchStart.Completed(invocations.mapIndexed { index, call ->
            ToolDispatchResult(call.id, if (index in reservation.unknownIndices) DispatchOutcome.Unknown(reservation.code)
                else DispatchOutcome.NotExecuted(reservation.code))
        })
        reservation as Reservation.Accepted
        fun admitStart(index: Int): ExecutionReceipt.NotExecuted? {
            var denial: ExecutionReceipt.NotExecuted? = null
            val admit = {
                if (cancelled()) false
                else { denial = plans[index].admit(contexts[index]); denial == null }
            }
            val started = owner?.toolStarts?.awaitStart(admit) ?: admit()
            return if (started) null else denial ?: ExecutionReceipt.NotExecuted("cancelled_before_execution")
        }
        var operationUnconfirmed = false
        var ledgerUnconfirmed = false
        fun stopped(index: Int): Boolean = cancelled() || ledgerUnconfirmed ||
            (operationUnconfirmed && (Thread.currentThread().isInterrupted ||
                !definitions[index].first.observeAfterUnconfirmedEffect))
        return ReceiptBatchStart.Completed(invocations.mapIndexed { index, call ->
            val entry = reservation.entries[index]
            if (entry.state == LedgerState.CONFIRMED) {
                // An earlier call in this batch may have revoked access since whole-batch admission.
                // Fence delivery without executing the tool or rewriting the original receipt.
                val denial = if (stopped(index)) ExecutionReceipt.NotExecuted("batch_stopped_before_execution")
                    else try {
                        val plan = plans[index]
                        plan.admit(contexts[index]) ?: plan.admitReplay(entry.payload)
                            ?: if (cancelled()) ExecutionReceipt.NotExecuted("batch_stopped_before_execution") else null
                    } catch (failure: Exception) {
                        if (failure is InterruptedException) Thread.currentThread().interrupt()
                        ExecutionReceipt.NotExecuted("context_admission_failed")
                    }
                return@mapIndexed ToolDispatchResult(call.id, if (denial != null)
                    DispatchOutcome.NotExecuted(denial.code)
                else DispatchOutcome.Confirmed(entry.payload, entry.isError, replayed = true))
            }
            if (entry.state == LedgerState.NOT_EXECUTED) return@mapIndexed ToolDispatchResult(call.id,
                DispatchOutcome.NotExecuted(entry.code))
            val receipt = if (stopped(index)) ExecutionReceipt.NotExecuted("batch_stopped_before_execution") else if (plans[index].isUserBarrier) {
                val denial = try { admitStart(index) } catch (failure: Exception) {
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                    ExecutionReceipt.NotExecuted(toolFailureCode(ToolFailureStage.ADMISSION, failure))
                }
                if (denial != null) {
                    ledger.finish(entry, denial)
                    return@mapIndexed ToolDispatchResult(call.id, DispatchOutcome.NotExecuted(denial.code))
                }
                val context = checkNotNull(contexts[index])
                return ReceiptBatchStart.Suspended(BarrierOffer(context, PendingToolCheckpoint(call.id)) { receipt ->
                    val outcome = try {
                        ledger.finish(entry, receipt)
                        when (receipt) {
                            is ExecutionReceipt.Confirmed -> DispatchOutcome.Confirmed(receipt.payload, receipt.isError)
                            is ExecutionReceipt.NotExecuted -> DispatchOutcome.NotExecuted(receipt.code, receipt.pathChange)
                            is ExecutionReceipt.Unknown -> DispatchOutcome.Unknown(receipt.code)
                        }
                    } catch (_: Exception) { DispatchOutcome.Unknown("receipt_persistence_failed") }
                    ToolDispatchResult(call.id, outcome)
                })
            } else {
                var enteredExecution = false
                var stage = ToolFailureStage.ADMISSION
                fun executePrepared(context: ToolExecutionContext?): ExecutionReceipt {
                    stage = ToolFailureStage.ADMISSION
                    admitStart(index)?.let { return it }
                    stage = ToolFailureStage.ADAPTER
                    enteredExecution = true
                    return plans[index].execute(context)
                }
                try {
                    val plan = plans[index]
                    val context = contexts[index]
                    if (plan.approveWrite == null) executePrepared(context)
                    else {
                        val original = checkNotNull(context)
                        stage = ToolFailureStage.APPROVAL
                        val startDenial = admitStart(index)
                        val approval = if (startDenial == null) plan.approveWrite.invoke(original) else null
                        when {
                            startDenial != null -> startDenial
                            approval == null -> ExecutionReceipt.NotExecuted(plan.approvalDeniedCode?.invoke(original) ?: "write_approval_denied")
                            approval.sessionId != task.sessionId || approval.taskId != task.taskId ||
                                approval.allowedWrites != setOf(plan.writeEffect) -> ExecutionReceipt.NotExecuted("write_approval_mismatch")
                            cancelled() -> ExecutionReceipt.NotExecuted("cancelled_before_execution")
                            else -> {
                                stage = ToolFailureStage.ADMISSION
                                plan.admit(original) ?: executePrepared(ToolExecutionContext(
                                    original.owner, original.invocation, approval, cancelled))
                            }
                        }
                    }
                } catch (failure: Exception) {
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                    val code = toolFailureCode(stage, failure)
                    if (enteredExecution) ExecutionReceipt.Unknown(code) else ExecutionReceipt.NotExecuted(code)
                }
            }
            val persisted = try { ledger.finish(entry, receipt); true } catch (_: Exception) { false }
            val outcome = when {
                !persisted && receipt !is ExecutionReceipt.NotExecuted -> DispatchOutcome.Unknown("receipt_persistence_failed")
                receipt is ExecutionReceipt.NotExecuted -> DispatchOutcome.NotExecuted(receipt.code, receipt.pathChange)
                receipt is ExecutionReceipt.Confirmed -> DispatchOutcome.Confirmed(receipt.payload, receipt.isError)
                receipt is ExecutionReceipt.Unknown -> DispatchOutcome.Unknown(receipt.code)
                else -> error("unreachable")
            }
            if (!persisted) ledgerUnconfirmed = true
            if (outcome is DispatchOutcome.Unknown) operationUnconfirmed = true
            ToolDispatchResult(call.id, outcome)
        })
    }
}
