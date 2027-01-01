package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** Source partitions for one reply, with separate presentation sections at prose boundaries. */
internal data class AssistantWorkflowContent(
    val work: WorkProcessUi?,
    val steps: List<MessageContentUi>,
    val body: List<MessageContentUi>,
    val plainNarration: Set<String> = emptySet(),
    val pending: List<MessageContentUi> = emptyList(),
    val leading: List<MessageContentUi> = emptyList(),
    val sections: List<AssistantWorkflowContent> = emptyList(),
) {
    val delivery: WorkStepUi? get() = steps.lastDelivery()
    fun presentationSections(): List<AssistantWorkflowContent> = sections.ifEmpty { listOf(this) }
}

private fun List<MessageContentUi>.lastDelivery(): WorkStepUi? =
    (lastOrNull() as? MessageContentUi.Tool)?.step?.takeIf { it.deliveredFiles.isNotEmpty() }

/** The active slot owns only the last applied partition. A tail delta may reuse the
 * unchanged prefix, never an old tail, a receipt, or a section after the first edit. */
private class AppliedPartition(var prefix: List<AssistantWorkflowContent> = emptyList())

@Composable
internal fun rememberWorkflowPartition(row: String, epoch: Long, source: AssistantWorkflowContent): List<AssistantWorkflowContent> {
    val applied = remember(row, epoch) { AppliedPartition() }
    val selected = remember(applied, WorkflowSnapshotKey(source)) {
        val next = source.presentationSections()
        val previous = applied.prefix
        var through = 0
        while (through < next.lastIndex && through < previous.size && previous[through] == next[through]) through++
        if (through == 0) next else List(next.size) { i -> if (i < through) previous[i] else next[i] }
    }
    // Never pin the mutable tail via a subList or publish a speculative composition.
    val prefix = remember(applied, WorkflowSnapshotKey(source)) {
        if (selected.size <= 1) emptyList() else selected.dropLast(1)
    }
    androidx.compose.runtime.SideEffect { applied.prefix = prefix }
    return selected
}

internal fun workflowSectionKey(rowKey: String, index: Int): String =
    if (index == 0) rowKey else "$rowKey:workflow-section:$index"

internal fun streamingBodyPart(turn: ChatTurnUi.Assistant, ordered: AssistantWorkflowContent,
    requestComplete: Boolean): String? = if (turn.isStreaming && turn.status == RunStatus.RUNNING && !requestComplete &&
    ordered.pending.isEmpty()) {
    val last = ordered.body.lastOrNull() ?: if (ordered.steps.isEmpty()) ordered.leading.lastOrNull() else null
    (last as? MessageContentUi.Text)?.itemId
} else null

/** Keep source partitions intact: reconnect offsets are classified before display filtering. */
internal fun AssistantWorkflowContent.withResolvedTerminalCards(): AssistantWorkflowContent {
    val visibleSteps = if (steps.all { it !is MessageContentUi.Tool || it.step.isVisibleInWorkflow }) steps
        else steps.filter { it !is MessageContentUi.Tool || it.step.isVisibleInWorkflow }
    val visibleWork = work?.withResolvedTerminalCards()
    if (sections.isEmpty() && visibleSteps === steps && visibleWork === work) return this
    return copy(work = visibleWork ?: work?.takeIf { visibleSteps.isNotEmpty() }?.copy(segments = emptyList()),
        steps = visibleSteps, sections = sections.map { it.withResolvedTerminalCards() })
}

internal fun WorkProcessUi.withResolvedTerminalCards(): WorkProcessUi? {
    if (segments.all { segment -> segment.steps.all { it.isVisibleInWorkflow } }) return this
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

internal enum class AssistantContentRole { LEADING, WORKFLOW, BODY, PENDING }

/** Classify before reconnect slicing or display filtering can change the stream's boundaries. */
internal fun List<MessageContentUi>.assistantContentRoles(running: Boolean): List<AssistantContentRole> {
    fun MessageContentUi.isStep() = this is MessageContentUi.Reasoning || this is MessageContentUi.Tool
    val firstStep = indexOfFirst { it.isStep() }
    if (firstStep < 0) return List(size) { AssistantContentRole.BODY }
    val lastStep = indexOfLast { it.isStep() }
    var inProse = false
    return mapIndexed { index, item ->
        when {
            index < firstStep -> AssistantContentRole.LEADING
            index > lastStep -> if (running) AssistantContentRole.PENDING else AssistantContentRole.BODY
            item.isStep() -> AssistantContentRole.WORKFLOW.also { inProse = false }
            item is MessageContentUi.Text -> AssistantContentRole.BODY.also { if (item.text.isNotBlank()) inProse = true }
            inProse -> AssistantContentRole.BODY
            else -> AssistantContentRole.WORKFLOW
        }
    }
}

internal fun orderedWorkflowContent(content: List<MessageContentUi>, roles: List<AssistantContentRole>,
    template: WorkProcessUi?, running: Boolean, preserveTemplate: Boolean = false): AssistantWorkflowContent {
    val sections = mutableListOf<AssistantWorkflowContent>()
    var leading = mutableListOf<MessageContentUi>()
    var steps = mutableListOf<MessageContentUi>()
    var body = mutableListOf<MessageContentUi>()
    var pending = mutableListOf<MessageContentUi>()
    fun flush(last: Boolean) {
        // A receipt closes only this card. The reply (including its protected prose tail)
        // stays live. Do not create an empty successor until another step actually arrives.
        val tail = last && steps.lastDelivery() == null
        val work = if (steps.isEmpty()) null else if (tail && sections.isEmpty() && preserveTemplate && template != null) template
        else WorkProcessUi(steps.mapNotNull { item -> when (item) {
            is MessageContentUi.Reasoning -> WorkSegmentUi(reasoning = item.reported, reasoningWindow = item.markdownWindow)
            is MessageContentUi.Tool -> WorkSegmentUi(steps = listOf(item.step))
            else -> null
        } }, summary = if (!tail) "已完成" else template?.summary ?: if (running) "进行中" else "已完成",
            running = tail && running, controlActivity = template?.controlActivity.takeIf { tail && running })
        sections += AssistantWorkflowContent(work, steps, body, pending = pending, leading = leading)
        leading = mutableListOf()
        steps = mutableListOf()
        body = mutableListOf()
        pending = mutableListOf()
    }
    content.forEachIndexed { index, item ->
        when (roles[index]) {
            AssistantContentRole.LEADING -> leading += item
            AssistantContentRole.WORKFLOW -> {
                if (steps.lastDelivery() != null || body.any { it !is MessageContentUi.Text || it.text.isNotBlank() }) {
                    flush(last = false)
                } else if (body.isNotEmpty()) {
                    // Only blank separators precede this step. Leaving them in the section's
                    // answer would close a running card on remount. Keep source offsets intact.
                    body.clear()
                }
                steps += item
            }
            AssistantContentRole.BODY -> body += item
            AssistantContentRole.PENDING -> pending += item
        }
    }
    flush(last = true)
    if (sections.size == 1) return sections.single()
    val aggregateWork = template?.takeIf { preserveTemplate } ?: sections.last().work?.copy(
        segments = sections.flatMap { it.work?.segments.orEmpty() })
    return AssistantWorkflowContent(aggregateWork, sections.flatMap { it.steps }, sections.flatMap { it.body },
        pending = sections.last().pending, leading = sections.first().leading, sections = sections)
}

// Presence checks on the layout, cover and resume paths must not partition a
// reply just to throw away every section. Mixed content takes precedence over
// the legacy template, including when the template still contains stale steps.
internal fun ChatTurnUi.Assistant.hasSourceSteps(): Boolean {
    if (content.isNotEmpty()) return content.any { it is MessageContentUi.Reasoning || it is MessageContentUi.Tool }
    return workProcess?.segments?.any { it.reasoning != null || it.steps.isNotEmpty() }
        ?: reportedReasoning.any { hasReportedReasoningText(it.text) || it.activeSinceNanos != null }
}

// A legacy control-only card can exist with no steps. Neither test filters
// undispatched tools: those are removed only after slicing the original source.
internal fun ChatTurnUi.Assistant.hasSourceWork(): Boolean =
    (content.isEmpty() && workProcess != null) || hasSourceSteps()

/** All tools remain steps regardless of where prose or a delivery splits the source. */
internal inline fun ChatTurnUi.Assistant.forEachSourceTool(visit: (WorkStepUi) -> Unit) {
    if (content.isNotEmpty()) {
        for (item in content) if (item is MessageContentUi.Tool) visit(item.step)
    } else {
        for (segment in workProcess?.segments.orEmpty()) for (step in segment.steps) visit(step)
    }
}

internal fun ChatTurnUi.Assistant.workflowContent(): AssistantWorkflowContent {
    if (content.isNotEmpty()) {
        val running = workProcess?.running ?: (status == RunStatus.RUNNING)
        return orderedWorkflowContent(content, content.assistantContentRoles(running), workProcess, running, preserveTemplate = true)
    }
    val work = workProcess ?: reportedReasoning.filter {
        hasReportedReasoningText(it.text) || it.activeSinceNanos != null
    }.takeIf { it.isNotEmpty() }?.let { reasoning ->
        WorkProcessUi(reasoning.map { WorkSegmentUi(reasoning = it) },
            summary = if (status == RunStatus.RUNNING) "思考中" else "已完成", running = status == RunStatus.RUNNING)
    }
    val steps = work?.segments.orEmpty().flatMap { segment -> buildList {
        segment.reasoning?.let { add(MessageContentUi.Reasoning(it, segment.reasoningWindow)) }
        segment.steps.forEach { add(MessageContentUi.Tool(it)) }
    } }
    val body = work?.segments.orEmpty().mapIndexedNotNull { index, segment ->
        segment.narration?.takeIf { it.isNotBlank() }?.let { text ->
            MessageContentUi.Text(segment.narrationId ?: "workflow-narration:$index", text, segment.narrationWindow)
        }
    } + finalContent.ifEmpty {
        if (finalText.isBlank()) emptyList() else listOf(MessageContentUi.Text("final", finalText))
    }
    if (steps.any { it is MessageContentUi.Tool && it.step.deliveredFiles.isNotEmpty() }) {
        val running = work?.running == true
        return orderedWorkflowContent(leadingContent + steps + body,
            List(leadingContent.size) { AssistantContentRole.LEADING } + List(steps.size) { AssistantContentRole.WORKFLOW } +
                List(body.size) { if (running) AssistantContentRole.PENDING else AssistantContentRole.BODY }, work, running)
    }
    return if (work?.running == true) AssistantWorkflowContent(work, steps, emptyList(), pending = body, leading = leadingContent)
    else AssistantWorkflowContent(work, steps, body, leading = leadingContent)
}

/** Only the unconfirmed final tail waits for the request boundary. */
internal fun AssistantWorkflowContent.admitAnswerTail(requestComplete: Boolean): AssistantWorkflowContent =
    if (!requestComplete || pending.isEmpty()) this else copy(body = body + pending, pending = emptyList(),
        sections = sections.map { it.admitAnswerTail(requestComplete) })

// A single unconfirmed snapshot may just be a separator or a restored tail. Only a
// committed append to the same live prose proves progression. This is not a request
// receipt: the card must still finish its handoff and the last part stays unsealed.
private class AppliedProse {
    var previous: MessageContentUi.Text? = null
    var growing = false
}

@Composable
internal fun AssistantWorkflowContent.withGrowingProse(turn: ChatTurnUi.Assistant, epoch: Long): AssistantWorkflowContent {
    if (pending.isEmpty() || turn.status != RunStatus.RUNNING || turn.workflowPrefixSealed || turn.reasoningStopped) return this
    val scope = LocalWorkflowVisualScope.current
    val first = pending.firstOrNull() as? MessageContentUi.Text ?: return this
    val applied = remember(scope, turn.ownerMessageId, turn.listKey, turn.actionKey, epoch, first.itemId) { AppliedProse() }
    val last = pending.last() as? MessageContentUi.Text
    val previous = applied.previous
    val eligible = turn.isStreaming && pending.all { it is MessageContentUi.Text } &&
        steps.none { it is MessageContentUi.Reasoning && it.reported.activeSinceNanos != null ||
            it is MessageContentUi.Tool && (it.step.state == WorkStepState.PENDING || it.step.state == WorkStepState.AWAITING_EXIT) }
    val growing = applied.growing || (eligible && previous != null && last != null &&
        if (previous.itemId == last.itemId) last.text.length > previous.text.length && last.text.startsWith(previous.text)
        else last.text.isNotBlank() && pending.any { it == previous })
    androidx.compose.runtime.SideEffect {
        applied.previous = last?.takeIf { eligible && it.text.isNotBlank() }
        applied.growing = growing
    }
    val display = growing || scope?.bodyWasReleased(turn.listKey) == true
    return remember(WorkflowSnapshotKey(this), display) { withLiveProse(display) }
}

// The same released text must remain available to the retained lane off screen.
// Do not admit following media or recursively change any other section.
internal fun AssistantWorkflowContent.withLiveProse(released: Boolean): AssistantWorkflowContent {
    if (!released || pending.firstOrNull() !is MessageContentUi.Text) return this
    val prose = pending.takeWhile { it is MessageContentUi.Text }
    return copy(body = body + prose, pending = pending.drop(prose.size))
}

/** Mixed content is authoritative; an empty legacy list is not evidence of body text. */
internal fun ChatTurnUi.Assistant.hasBodyTextActions(): Boolean =
    if (content.isNotEmpty()) content.any { it is MessageContentUi.Text && it.text.isNotBlank() }
    else leadingContent.any { it.text.isNotBlank() } ||
        if (finalContent.isNotEmpty()) finalContent.any { it.text.isNotBlank() } else finalText.isNotBlank()

/** Assistant prose in reading order, without protected workflow tail text, tool payloads or thinking. */
private fun AssistantWorkflowContent.actionProse(): Sequence<String> =
    (leading.asSequence() + body.asSequence())
        .filterIsInstance<MessageContentUi.Text>().map { it.text }.filter { it.isNotBlank() }

internal fun AssistantWorkflowContent.hasMessageActionText(): Boolean = actionProse().any()

internal fun ChatTurnUi.Assistant.messageActionText(): String? =
    workflowContent().actionProse().joinToString("\n\n").takeIf { it.isNotEmpty() }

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
    // With only text there is no step to create a leading or pending partition.
    // A blank mixed or legacy part still overrides the fallback finalText.
    if (content.isNotEmpty()) return content.all { it is MessageContentUi.Text } &&
        (allowEmpty || content.any { it is MessageContentUi.Text && it.text.isNotBlank() })
    if (finalContent.isNotEmpty()) return allowEmpty || finalContent.any { it.text.isNotBlank() }
    return allowEmpty || finalText.isNotBlank()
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

/** A reference invalidates the comparison; a business ID is never a revision. */
@androidx.compose.runtime.Stable
internal class NavigationInput<T>(val value: T) {
    override fun equals(other: Any?) = other is NavigationInput<*> && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}

private class LastAppliedInput<T>(var input: NavigationInput<T>)

/** Preserve the structural equality of existing effect/remember keys. Compose can keep
 * an older, equal key in its slot for many frames. Compare once per publication, not
 * once per reader per frame. An abandoned composition must not advance the baseline. */
@Composable
internal fun <T> rememberEqualNavigationInput(input: NavigationInput<T>): T {
    val applied = remember { LastAppliedInput(input) }
    val selected = remember(input) {
        val previous = applied.input
        if (previous.value === input.value || previous.value == input.value) previous else input
    }
    if (selected !== applied.input) androidx.compose.runtime.SideEffect { applied.input = selected }
    return selected.value
}

/** Repartitioning a multi-section reply also builds a fresh last card. Compare the
 * resolved card at this boundary, not the aggregate answer. The new section always
 * owns its prose, pending content, receipts and decisions about disclosure. */
@Composable
internal fun AssistantWorkflowContent.withRetainedSteps(): AssistantWorkflowContent {
    val retained = rememberEqualNavigationInput(NavigationInput(steps))
    val card = rememberEqualNavigationInput(NavigationInput(work))
    val narration = rememberEqualNavigationInput(NavigationInput(plainNarration))
    return remember(WorkflowSnapshotKey(this)) {
        if (retained === steps && card === work && narration === plainNarration) this
        else copy(steps = retained, work = card, plainNarration = narration)
    }
}

/** Only a projection key, not a receipt. A replacement may change any nested section. */
internal class WorkflowSnapshotKey(private val source: AssistantWorkflowContent) {
    override fun equals(other: Any?) = other is WorkflowSnapshotKey && source === other.source
    override fun hashCode() = System.identityHashCode(source)
}

/** Retain the unchanged workflow independently of an appended final answer. */
@Composable
internal fun rememberAssistantWorkflowContent(turn: ChatTurnUi.Assistant): AssistantWorkflowContent {
    val prepared = LocalArchivePlan.current?.workflow(turn)
    if (prepared != null) return prepared
    val snapshot = ReplySnapshotKey(turn)
    val applied = remember(turn.listKey, turn.ownerMessageId) { AppliedWorkflow() }
    val ordered = remember(snapshot, applied) { applied.project(turn) }
    androidx.compose.runtime.SideEffect { applied.commit(turn, ordered) }
    // An equal replacement need not become Compose's stored remember key. Without
    // the publication key every unrelated bind can walk the same tool trees again.
    val work = rememberEqualNavigationInput(NavigationInput(ordered.work))
    val steps = rememberEqualNavigationInput(NavigationInput(ordered.steps))
    val narration = rememberEqualNavigationInput(NavigationInput(ordered.plainNarration))
    // All fields come from this one immutable input. Do not compare the entire
    // section tree again after retaining the individual workflow inputs above.
    return remember(snapshot) {
        ordered.copy(work = work, steps = steps, plainNarration = narration)
    }
}
