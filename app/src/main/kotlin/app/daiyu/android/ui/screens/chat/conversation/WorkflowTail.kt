package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import java.lang.ref.WeakReference

// Borrow one applied source, not a chain of publications. This is upstream of
// disclosure, entrance, paint admission and parser state; none of them are cached.
internal class AppliedWorkflow {
    private var input: WeakReference<ChatTurnUi.Assistant>? = null
    private var result: WeakReference<AssistantWorkflowContent>? = null

    fun project(next: ChatTurnUi.Assistant): AssistantWorkflowContent {
        val before = input?.get()
        val prior = result?.get()
        if (before != null && prior != null) {
            if (before === next) return prior
            appendWorkflow(before, prior, next)?.let { return it }
        }
        return next.workflowContent()
    }

    fun commit(turn: ChatTurnUi.Assistant, workflow: AssistantWorkflowContent) {
        if (input?.get() === turn && result?.get() === workflow) return
        input = WeakReference(turn)
        result = WeakReference(workflow)
    }
}

private fun <T> List<T>.sameLead(next: List<T>): Boolean {
    if (isEmpty() || size != next.size) return false
    for (i in 0 until lastIndex) if (this[i] != next[i]) return false
    return true
}

private fun <T> List<T>.replacingTail(tail: T): List<T> = List(size) { if (it == lastIndex) tail else this[it] }

// Classifying the ordered stream depends on the first and last step, the
// intervening non-blank prose and the delivery boundaries. Only extending the
// existing final item can preserve them. No assumption about its Markdown AST.
internal fun appendWorkflow(before: ChatTurnUi.Assistant, prior: AssistantWorkflowContent,
    next: ChatTurnUi.Assistant): AssistantWorkflowContent? {
    if (!before.isStreaming || !next.isStreaming || before.status != RunStatus.RUNNING || next.status != RunStatus.RUNNING ||
        before.stopRequested || next.stopRequested || before.workflowPrefixSealed || next.workflowPrefixSealed ||
        before.cleanupUnconfirmed || next.cleanupUnconfirmed || before.reconnectSource != null || next.reconnectSource != null ||
        before.listKey != next.listKey || before.ownerMessageId != next.ownerMessageId || before.id != next.id ||
        before.error != next.error || before.assistantIdentity != next.assistantIdentity ||
        before.segmentIndex != next.segmentIndex || before.sourceListKeys != next.sourceListKeys ||
        before.sourceSegmentIndices != next.sourceSegmentIndices || before.leadingContent != next.leadingContent) return null
    val mixed = before.content.isNotEmpty()
    if (mixed != next.content.isNotEmpty()) return null
    val a = before.workProcess
    val b = next.workProcess
    if (a?.controlActivity != null || b?.controlActivity != null || a?.running == false || b?.running == false) return null
    // An aggregate produced around a delivery is not the original work template.
    // Replacing one alias there could incorrectly reopen an already closed card.
    if (!mixed && a != null && prior.work != a) return null
    val section = prior.sections.lastOrNull() ?: prior
    val items = if (mixed) before.content else before.finalContent
    val updated = if (mixed) next.content else next.finalContent
    val text = updated.lastOrNull() as? MessageContentUi.Text
    if (text != null && a == b) {
        val old = items.lastOrNull() as? MessageContentUi.Text ?: return null
        if (old.markdownWindow != null || old.replyImageOwner != null || old.copy(text = text.text) != text ||
            text.text.length <= old.text.length || !text.text.startsWith(old.text) || !items.sameLead(updated) ||
            before.reportedReasoning != next.reportedReasoning) return null
        val pending = section.pending.isNotEmpty()
        val lead = if (pending) section.pending else section.body
        if (lead.lastOrNull() != old) return null
        val changed = if (pending) section.copy(pending = lead.replacingTail(text))
            else section.copy(body = lead.replacingTail(text))
        if (section === prior) return changed
        val parts = prior.sections.replacingTail(changed)
        return if (pending) prior.copy(sections = parts, pending = changed.pending)
            else prior.copy(sections = parts, body = prior.body.replacingTail(text))
    }
    if (a == null || b == null || a.summary != b.summary || !a.segments.sameLead(b.segments) ||
        before.finalContent != next.finalContent || before.finalText != next.finalText) return null
    val first = a.segments.last()
    val last = b.segments.last()
    val old = first.reasoning ?: return null
    val now = last.reasoning ?: return null
    if (first.steps.isNotEmpty() || first.reasoningWindow != null || first.copy(reasoning = now) != last ||
        old.activeSinceNanos == null || old.copy(text = now.text) != now || now.text.length <= old.text.length ||
        !now.text.startsWith(old.text) || section.work?.running != true) return null
    if (before.reportedReasoning.isNotEmpty() || next.reportedReasoning.isNotEmpty()) {
        if (!before.reportedReasoning.sameLead(next.reportedReasoning) ||
            before.reportedReasoning.last() != old || next.reportedReasoning.last() != now) return null
    }
    val item = MessageContentUi.Reasoning(old)
    val replacement = MessageContentUi.Reasoning(now)
    if (mixed && (!items.sameLead(updated) || items.last() != item || updated.last() != replacement)) return null
    if (section.steps.lastOrNull() != item || prior.steps.lastOrNull() != item || prior.work != a) return null
    val steps = section.steps.replacingTail(replacement)
    if (section === prior) return section.copy(work = b, steps = steps)
    // Multiple mixed sections have independently constructed work lists. A
    // compact delivery with synthetic aggregate work falls back to full mapping.
    if (!mixed) return null
    val work = section.work
    val end = work.segments.lastOrNull() ?: return null
    if (end.reasoning != old) return null
    val changed = section.copy(work = work.copy(segments = work.segments.replacingTail(end.copy(reasoning = now))), steps = steps)
    return prior.copy(work = b, steps = prior.steps.replacingTail(replacement), sections = prior.sections.replacingTail(changed))
}
