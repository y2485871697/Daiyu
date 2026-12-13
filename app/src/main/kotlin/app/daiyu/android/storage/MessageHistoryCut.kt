package app.daiyu.android.storage

import app.daiyu.android.domain.*

/** Cut authoritative logical history, then retain its physical owners and matching supplements. */
internal object MessageHistoryCut {
    fun index(history: List<Message>, target: MessageActionTarget): Int {
        val logical = MessageHistory.expand(history)
        val matches = logical.indices.filter { logical[it].id == target.messageId && logical[it].role == target.role }
        return matches.getOrNull(target.segmentIndex) ?: error("消息段已变化；请刷新")
    }

    fun prefix(history: List<Message>, count: Int): List<Message> {
        val expanded = MessageHistory.expandWithSources(history)
        require(count in 0..expanded.size)
        val selected = expanded.take(count)
        val identities = selected.map { it.message.id }.toSet()
        val selectedCounts = selected.groupingBy { it.sourcePhysicalIndex }.eachCount()
        val result = history.mapIndexedNotNull { index, row ->
            if (row.historySegments.isEmpty()) row.takeIf { row.id in identities }
            else {
                val size = selectedCounts[index] ?: 0
                if (size == 0) null else retainSegments(row, size)
            }
        }
        check(MessageHistory.expand(result) == expanded.take(count).map { it.message }) { "消息截点未闭合" }
        return result
    }

    fun retainSegments(row: Message, size: Int): Message {
        require(size in 0..row.historySegments.size)
        if (size == row.historySegments.size) return row
        require(size > 0)
        val segments = row.historySegments.take(size)
        val assistant = segments.filter { it.role == Message.ASSISTANT_ROLE }
        return row.copy(blocks = assistant.flatMap { it.blocks }, protocolItems = assistant.flatMap { it.protocolItems },
            historySegments = segments)
    }
}

/** Payload-free topology and revision witnesses for destructive cuts. */
internal data class StreamedMessageCut(val original: List<Message>, val retained: List<Message>,
    val witnesses: Map<String, String>)

/** An edit commits with send; explicit regeneration can commit its exact cut before preparing the send. */
internal data class MessageRevision(val target: MessageActionTarget, val original: List<Message>,
    val prefix: List<Message>, val user: Message, val originalUser: Message,
    val videos: List<app.daiyu.android.model.videos.MessageVideoInput> = emptyList(),
    val regenerationRetained: List<Message>? = null, val streamedCut: StreamedMessageCut? = null) {
    fun regenerationDiscardedRuns(): Set<String> {
        val source = streamedCut?.original ?: original
        val retained = (streamedCut?.retained ?: checkNotNull(regenerationRetained)).associateBy { it.id }
        return source.asSequence().filter { it.role == Message.ASSISTANT_ROLE && it != retained[it.id] }
            .map { it.runId.value }.toSet()
    }
}
