package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** One ordered host from the first thought onward, including later image/question projections. */
internal data class AssistantWorkflowContent(
    val work: WorkProcessUi?,
    val steps: List<MessageContentUi>,
    val body: List<MessageContentUi>,
    val plainNarration: Set<String> = emptySet(),
    val pending: List<MessageContentUi> = emptyList(),
    val leading: List<MessageContentUi> = emptyList(),
)

internal fun streamingBodyPart(turn: ChatTurnUi.Assistant, ordered: AssistantWorkflowContent,
    requestComplete: Boolean): String? = if (turn.isStreaming && turn.status == RunStatus.RUNNING && !requestComplete &&
    ordered.pending.isEmpty()) {
    val last = ordered.body.lastOrNull() ?: if (ordered.steps.isEmpty()) ordered.leading.lastOrNull() else null
    (last as? MessageContentUi.Text)?.itemId
} else null

/** Keep source partitions intact: reconnect offsets are classified before display filtering. */
internal fun AssistantWorkflowContent.withResolvedTerminalCards(): AssistantWorkflowContent {
    val visibleSteps = steps.filter { it !is MessageContentUi.Tool || it.step.isVisibleInWorkflow }
    val visibleWork = work?.withResolvedTerminalCards()
    return copy(work = visibleWork ?: work?.takeIf { visibleSteps.isNotEmpty() }?.copy(segments = emptyList()),
        steps = visibleSteps)
}

internal fun WorkProcessUi.withResolvedTerminalCards(): WorkProcessUi? {
    val visibleSegments = segments.mapNotNull { segment ->
        val steps = segment.steps.filter { it.isVisibleInWorkflow }
        when {
            steps.size == segment.steps.size -> segment
            steps.isEmpty() && segment.narration.isNullOrBlank() && segment.reasoning == null -> null
            else -> segment.copy(steps = steps)
        }
    }
    if (visibleSegments == segments) return this
    return if (visibleSegments.isEmpty()) null else copy(segments = visibleSegments)
}

internal fun ChatTurnUi.Assistant.workflowContent(): AssistantWorkflowContent {
    if (content.isNotEmpty()) {
        val lastStep = content.indexOfLast { it is MessageContentUi.Reasoning || it is MessageContentUi.Tool }
        if (lastStep < 0) return AssistantWorkflowContent(null, emptyList(), content)
        val firstStep = content.indexOfFirst { it is MessageContentUi.Reasoning || it is MessageContentUi.Tool }
        val leading = content.take(firstStep)
        val split = lastStep + 1
        val steps = content.subList(firstStep, split)
        val work = workProcess ?: WorkProcessUi(steps.mapNotNull {
            when (it) {
                is MessageContentUi.Reasoning -> WorkSegmentUi(reasoning = it.reported)
                is MessageContentUi.Tool -> WorkSegmentUi(steps = listOf(it.step))
                else -> null
            }
        }, summary = if (status == RunStatus.RUNNING) "进行中" else "已完成", running = status == RunStatus.RUNNING)
        val tail = content.drop(split)
        return if (work.running) AssistantWorkflowContent(work, steps, emptyList(), pending = tail, leading = leading)
        else AssistantWorkflowContent(work, steps, tail, leading = leading)
    }
    val work = workProcess ?: reportedReasoning.filter {
        hasReportedReasoningText(it.text) || it.activeSinceNanos != null
    }.takeIf { it.isNotEmpty() }?.let { reasoning ->
        WorkProcessUi(reasoning.map { WorkSegmentUi(reasoning = it) },
            summary = if (status == RunStatus.RUNNING) "思考中" else "已完成", running = status == RunStatus.RUNNING)
    }
    val narration = mutableSetOf<String>()
    val steps = work?.segments.orEmpty().flatMapIndexed { index, segment -> buildList {
        if (!segment.narration.isNullOrBlank()) {
            val id = segment.narrationId ?: "workflow-narration:$index"
            // Narration uses the same Markdown projection as mixed-content replies.
            add(MessageContentUi.Text(id, segment.narration, segment.narrationWindow))
        }
        segment.reasoning?.let { add(MessageContentUi.Reasoning(it, segment.reasoningWindow)) }
        segment.steps.forEach { add(MessageContentUi.Tool(it)) }
    } }
    val body = finalContent.ifEmpty {
        if (finalText.isBlank()) emptyList() else listOf(MessageContentUi.Text("final", finalText))
    }
    return if (work?.running == true) AssistantWorkflowContent(work, steps, emptyList(), narration, pending = body, leading = leadingContent)
    else AssistantWorkflowContent(work, steps, body, narration, leading = leadingContent)
}

/** A quiet workflow can still gain another reasoning item or tool. Only the exact request
 * boundary can promote its ambiguous live tail; terminal and leading bodies already have a lane. */
internal fun AssistantWorkflowContent.admitAnswerTail(requestComplete: Boolean): AssistantWorkflowContent =
    if (!requestComplete || pending.isEmpty()) this else copy(body = body + pending, pending = emptyList())

/** Mixed content is authoritative; an empty legacy list is not evidence of body text. */
internal fun ChatTurnUi.Assistant.hasBodyTextActions(): Boolean =
    if (content.isNotEmpty()) content.any { it is MessageContentUi.Text && it.text.isNotBlank() }
    else leadingContent.any { it.text.isNotBlank() } ||
        if (finalContent.isNotEmpty()) finalContent.any { it.text.isNotBlank() } else finalText.isNotBlank()

/** Assistant prose in reading order, without protected workflow tail text, tool payloads or thinking. */
private fun ChatTurnUi.Assistant.actionProse(): Sequence<String> {
    val workflow = workflowContent()
    return (workflow.leading.asSequence() + workflow.steps.asSequence() + workflow.body.asSequence())
        .filterIsInstance<MessageContentUi.Text>().map { it.text }.filter { it.isNotBlank() }
}

internal fun ChatTurnUi.Assistant.hasMessageActionText(): Boolean = actionProse().any()

internal fun ChatTurnUi.Assistant.messageActionText(): String? =
    actionProse().joinToString("\n\n").takeIf { it.isNotEmpty() }

/** The latest step of a running workflow is a thought whose text is still arriving. */
internal fun ChatTurnUi.Assistant.hasLiveWorkflowReasoning(): Boolean {
    if (status != RunStatus.RUNNING) return false
    val reasoning = when {
        workProcess != null -> workProcess.segments.lastOrNull { it.reasoning != null || it.steps.isNotEmpty() }
            ?.takeIf { it.steps.isEmpty() }?.reasoning
        content.isNotEmpty() -> (content.lastOrNull { it is MessageContentUi.Reasoning || it is MessageContentUi.Tool }
            as? MessageContentUi.Reasoning)?.reported
        else -> reportedReasoning.lastOrNull()
    } ?: return false
    return reasoning.activeSinceNanos != null && hasReportedReasoningText(reasoning.text)
}

internal fun ChatTurnUi.Assistant.isPlainStreamingBody(): Boolean =
    status == RunStatus.RUNNING && isStreaming && !stopRequested && hasPlainTextBody()

internal fun ChatTurnUi.Assistant.hasPlainTextBody(allowEmpty: Boolean = false): Boolean {
    if (!error.isNullOrBlank() ||
        workProcess != null || reportedReasoning.isNotEmpty() || leadingContent.isNotEmpty() || reconnectSource != null) return false
    val source = workflowContent()
    return source.work == null && source.steps.isEmpty() && source.leading.isEmpty() && source.pending.isEmpty() &&
        source.body.all { it is MessageContentUi.Text } &&
        (allowEmpty || source.body.any { it is MessageContentUi.Text && it.text.isNotBlank() })
}

internal fun MessageContentUi.workflowKey(index: Int): String = when (this) {
    is MessageContentUi.Reasoning -> "reasoning:${reported.itemId}"
    is MessageContentUi.Tool -> "tool:${step.renderKey}"
    is MessageContentUi.Text -> "text:$itemId"
    is MessageContentUi.Image -> messageImagePreviewKey(image)
    is MessageContentUi.Video -> messageVideoPreviewKey(video)
}

internal fun visibleWorkflowKeys(content: List<MessageContentUi>, handoff: ReasoningHandoff): List<String> {
    val visible = mutableListOf<String>()
    for ((index, item) in content.withIndex()) {
        visible += item.workflowKey(index)
        if (item is MessageContentUi.Reasoning && !handoff.ready(item.reported)) break
    }
    return visible
}

/** Retain the unchanged workflow independently of an appended final answer. */
@Composable
internal fun rememberAssistantWorkflowContent(turn: ChatTurnUi.Assistant): AssistantWorkflowContent {
    val ordered = remember(turn) { turn.workflowContent() }
    val work = remember(ordered.work) { ordered.work }
    val steps = remember(ordered.steps) { ordered.steps }
    val narration = remember(ordered.plainNarration) { ordered.plainNarration }
    return remember(work, steps, ordered.body, narration, ordered.pending, ordered.leading) {
        AssistantWorkflowContent(work, steps, ordered.body, narration, ordered.pending, ordered.leading)
    }
}
