package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.MessageMediaVideoBinding
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.timeline.ChatTimelineEntry
import java.util.IdentityHashMap

/** Estimate the objects the archive keeps, not the decoded DB envelope used to build them.
 * Tool results and media bytes absent from this projection are not charged to its cache.
 * A string shared by narration, reconnect and copy actions is counted only once. */
internal fun indexedHistoryRenderBytes(turns: List<ChatTurnUi>, timeline: List<ChatTimelineEntry>,
    copyText: Map<String, String>, videos: List<MessageMediaVideoBinding>): Long = RenderCost().apply {
    turns.forEach(::turn)
    timeline.forEach(::entry)
    copyText.forEach { (key, value) -> bytes += 48; text(key, value) }
    videos.forEach { bytes += 64; text(it.physicalMessageId, it.runId); video(it.video) }
}.bytes

private class RenderCost {
    private val seen = IdentityHashMap<Any, Unit>()
    var bytes = 256L

    private fun visit(value: Any, overhead: Long, measure: () -> Unit) {
        bytes += 8 // reference slot, even when two lanes share an object
        if (seen.put(value, Unit) == null) { bytes += overhead; measure() }
    }

    fun text(vararg values: String?) = values.forEach { value ->
        if (value != null) visit(value, 40) { bytes += value.length.toLong() * 2 }
    }

    private fun window(value: MarkdownSourceWindow?) {
        if (value != null) visit(value, 48) {
            text(value.source)
            value.coordinates?.let { offsets -> visit(offsets, 48) { bytes += (offsets.rawLength.toLong() + 1) * 4 } }
        }
    }

    private fun reasoning(value: ReportedReasoning?) {
        if (value != null) visit(value, 96) { text(value.itemId, value.text) }
    }

    fun video(value: MessageVideoUi) = visit(value, 160) {
        val ref = value.reference
        text(value.expectedOwner.conversationId, value.expectedOwner.messageId,
            ref.owner.conversationId, ref.owner.messageId, ref.id, ref.mime, ref.sha256)
    }

    private fun item(value: MessageContentUi) = visit(value, 64) {
        when (value) {
            is MessageContentUi.Text -> { text(value.itemId, value.text); window(value.markdownWindow) }
            is MessageContentUi.Reasoning -> { reasoning(value.reported); window(value.markdownWindow) }
            is MessageContentUi.Tool -> { step(value.step); text(value.arguments, value.result) }
            is MessageContentUi.Image -> with(value.image) {
                bytes += 160
                text(expectedOwner.conversationId, expectedOwner.messageId, reference.owner.conversationId,
                    reference.owner.messageId, reference.id, reference.mime, reference.sha256)
            }
            is MessageContentUi.Video -> video(value.video)
        }
    }

    private fun step(value: WorkStepUi) = visit(value, 240) {
        text(value.id, value.name, value.detail, value.toolName, value.category, value.dedicatedKey,
            value.operationGlyph, value.executionTargetLabel, value.renderKey)
        value.owner?.let { bytes += 48; text(it.conversationId, it.runId, it.messageId) }
        value.sections.forEach { bytes += 48; text(it.title, it.text) }
        value.categoryDetails?.let { details -> visit(details, 96) {
            text(details.heading, details.notice)
            fields(details.fields)
            details.items.forEach { bytes += 48; text(it.title); fields(it.fields) }
            with(details.rich) {
                bytes += 128
                text(source, operation)
                fields(this.fields)
                documents.forEach(::document)
                technical.forEach(::document)
                prose?.let(::document)
                entries.forEach {
                    bytes += 64; text(it.title, it.group); fields(it.fields); it.documents.forEach(::document)
                }
            }
        } }
    }

    private fun fields(values: List<ToolFieldUi>) = values.forEach { bytes += 48; text(it.label, it.value) }
    private fun document(value: ToolDisclosureUi) = visit(value, 48) { text(value.title, value.text) }

    fun turn(value: ChatTurnUi) = visit(value, 256) {
        text(value.id, value.timestamp, value.listKey, value.ownerMessageId)
        when (value) {
            is ChatTurnUi.User -> {
                text(value.text, value.attachmentLabel)
                value.content.forEach(::item)
            }
            is ChatTurnUi.Assistant -> with(value) {
                text(finalText, error)
                sourceListKeys.forEach { text(it) }
                bytes += sourceSegmentIndices.size.toLong() * 24
                assistantIdentity?.let { bytes += 48; text(it.assistantId, it.name, it.avatarPng) }
                reportedReasoning.forEach(::reasoning)
                content.forEach(::item)
                finalContent.forEach(::item)
                leadingContent.forEach(::item)
                reconnectSource?.let {
                    bytes += 112
                    text(it.owner.conversationId, it.owner.runId, it.owner.messageId)
                    it.content.forEach(::item)
                }
                workProcess?.let { work -> visit(work, 72) {
                    text(work.summary)
                    work.segments.forEach { segment -> visit(segment, 96) {
                        text(segment.narration, segment.narrationId)
                        reasoning(segment.reasoning)
                        window(segment.narrationWindow)
                        window(segment.reasoningWindow)
                        segment.steps.forEach(::step)
                    } }
                } }
            }
        }
    }

    fun entry(value: ChatTimelineEntry) = visit(value, 192) {
        text(value.id, value.anchor.conversationId, value.anchor.runId, value.anchor.messageId)
        when (value) {
            is ChatTimelineEntry.Compression -> {
                text(value.summary, value.agentLabel, value.failure)
                value.model?.let { text(it.providerId, it.model, it.protocol, it.providerName) }
            }
            is ChatTimelineEntry.ContextLimit -> text(value.agentLabel)
            is ChatTimelineEntry.Reconnect -> text(value.status, value.reason, value.model)
            is ChatTimelineEntry.Stopped -> Unit
        }
    }
}
