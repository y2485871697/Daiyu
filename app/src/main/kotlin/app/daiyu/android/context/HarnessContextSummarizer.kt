package app.daiyu.android.context

import app.daiyu.android.diagnostics.SummaryTrace
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.DaiyuContextEstimate
import java.util.UUID

/** Replay a fitting prefix once; larger histories use bounded, text-only evidence chunks. */
internal class HarnessContextSummarizer(
    private val bound: BoundSummaryModel,
    private val cancellation: ContextPreparationCancellation,
    private val tools: List<ToolDefinition> = emptyList(),
    private val systemPrompt: String = "",
    private val nextModel: (() -> BoundSummaryModel)? = null,
    private val archiveToolResult: ((Message, ContextPreparationCancellation) -> String)? = null,
) : ContextSummarizer {
    override val displayIdentity get() = bound.displayIdentity
    override fun summarize(input: CompressionInput): String = SummaryTrace.measure(input.traceBatch) { summarize(input, it) }

    private fun summarize(input: CompressionInput, trace: SummaryTrace?): String {
        cancellation.check()
        require(input.originals.isNotEmpty()) { "摘要原文为空" }
        val deadline = bound.startDeadline()
        trace?.stage(SummaryTrace.Phase.PREPARE, 0) { deadline.idleExpired }
        val originals = freezeContextMessages(input.originals)
        val evidence = DaiyuSummaryEvidence.prepare(originals, cancellation, archiveToolResult)
        val sourceEvidence = if (bound.requireCheckpointFormat) DaiyuCheckpointEvidence.collect(originals, cancellation) else null
        val evidencePrompt = sourceEvidence?.prompt().orEmpty()
        fun finish(summary: String) = sourceEvidence?.finish(summary) ?: summary
        val directive = if (bound.requireCheckpointFormat) listOf(
            SummaryCheckpoint.instructionFor(input.checkpointTargetTokens), evidencePrompt)
            .filter(String::isNotEmpty).joinToString("\n") else HarnessCompactionPrompt.forCheckpointTarget(input.checkpointTargetTokens)
        val id = UUID.randomUUID().toString()
        val instruction = Message(MessageId("summary-directive-$id"), originals.first().conversationId,
            RunId("summary-request-$id"), Message.USER_ROLE,
            listOf(MessageBlock.Text("compaction-directive", directive)),
            RunStatus.COMPLETED)
        val replay = evidence.messages + instruction
        val budget = minOf(bound.inputBudgetTokens, DaiyuContextEstimate.summaryInputLimit(
            bound.contextWindowTokens, DaiyuContextEstimate.summaryOutputLimit(bound.contextWindowTokens)))
        val inputTokens = DaiyuCompaction.request(replay, tools, systemPrompt, includeScreen = false)
        app.daiyu.android.diagnostics.RuntimeDiagnostics.event(
            app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.SUMMARY_PREPARE,
            app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.SUMMARY_REPLAY_BUDGET,
            count = inputTokens, size = budget)
        if (bound.recovery?.hasProgress == true || inputTokens > budget || !evidence.replayable || !DaiyuSummaryEvidence.canReplay(replay, bound.outputPolicy?.protocol)) return ModelContextSummarizer(bound, cancellation, nextModel,
            planningBudget = budget).summarizePrepared(input.copy(originals = evidence.messages), deadline, sourceEvidence, trace)
        trace?.stage(SummaryTrace.Phase.REPLAY, 1) { deadline.idleExpired }
        fun complete(requests: DaiyuSummaryRequest): String {
            requests.part = trace?.let { SummaryTrace.Part(it, SummaryTrace.Phase.REPLAY) }
            val candidateDeadline = requests.startRequest()
            val candidate = requests.complete(candidateDeadline, replay, inputTokens, tools, systemPrompt)
            if (!bound.requireCheckpointFormat) return candidate
            val diagnostics = CheckpointDiagnostics(requests)
            SummaryCheckpoint.validate(candidate) { diagnostics.rejected(it) }?.let { return finish(it) }
            if (bound.fallback != null) throw ModelRequestException(ModelFailure.PROTOCOL)
            requests.part = requests.part?.copy(repair = true)
            val repairDeadline = requests.startRequest()
            trace?.stage(SummaryTrace.Phase.REPAIR, 1) { repairDeadline.idleExpired }
            val repair = instruction.copy(blocks = listOf(MessageBlock.Text("compaction-repair",
                SummaryCheckpoint.repairPrompt(candidate, input.checkpointTargetTokens, diagnostics))))
            val repairTokens = DaiyuCompaction.request(listOf(repair), emptyList(), "", includeScreen = false)
            require(repairTokens <= budget) { "摘要格式修复输入超限" }
            repairDeadline.check()
            val repaired = requests.complete(repairDeadline, listOf(repair), repairTokens)
            return finish(requireNotNull(SummaryCheckpoint.validate(repaired) { diagnostics.rejected(it) }, diagnostics::message))
        }
        val next = nextModel ?: return complete(DaiyuSummaryRequest(bound, cancellation, deadline, null))
        return SummaryBatch(deadline, cancellation, 1).use { batch -> complete(batch.requests(bound, next)) }
    }
}
