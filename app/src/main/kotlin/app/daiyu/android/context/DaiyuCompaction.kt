package app.daiyu.android.context

import app.daiyu.android.domain.*

internal object DaiyuCompaction {
    // Application payload guard, independent of model windows and provider usage.
    const val MAX_INPUT_BYTES = 384L * 1024

    fun bytes(value: String): Long = Utf8Payload.byteCount(value, Long.MAX_VALUE)

    // Compare only the replaced blocks, never duplicate their protocol mirrors or
    // charge the unchanged system prompt / tail. The replacement includes its frame.
    fun payloadBytes(rows: List<Message>): Long = rows.sumOf { row ->
        row.blocks.sumOf { block -> when (block) {
            is MessageBlock.Text -> bytes(block.text)
            is MessageBlock.Image -> block.reference.bytes.toLong()
            is MessageBlock.Video -> block.bytes
            is MessageBlock.Tool -> bytes(block.invocation.id.value) + bytes(block.invocation.name) +
                bytes(block.invocation.arguments) + bytes(block.result.orEmpty())
        } }
    }

    // Replay also holds native protocol items and request definitions. Oversized
    // inputs go through the bounded text-only evidence path instead.
    fun replayBytes(rows: List<Message>, tools: List<ToolDefinition>, system: String): Long =
        bytes(system) + payloadBytes(rows) + rows.sumOf { it.protocolItems.sumOf(::bytes) } +
            tools.sumOf { bytes(it.name) + bytes(it.description) + bytes(it.parameters) }

    /** A handoff consumes every sealed exchange. A trailing request and its supplements
     * have not received a reply yet and are not history. Neither size nor protocol
     * can turn a resolved tool batch back into a required raw message. */
    fun cut(history: List<Message>, window: Long?, idle: Boolean = false): Int {
        if (window == null || window <= 0) return 0
        val first = history.indexOfFirst { it.role != "system" }
        if (first < 0) return 0
        val minimum = first + if (SummaryCheckpoint.isReplayMessage(history[first])) 1 else 0
        var end = history.indexOfFirst { it.status == RunStatus.RUNNING || TokenTailCompression.blocksCut(it) }
            .takeIf { it >= 0 } ?: history.size
        // Idle histories must end at an answer. In a running request only the open
        // user batch is protected; older runs can also end without an answer.
        val pending = history.getOrNull(end - 1)?.runId
        while (end > minimum && history[end - 1].role == Message.USER_ROLE &&
            (idle || history[end - 1].runId == pending)) end--
        return end.takeIf { it > minimum } ?: 0
    }
}
