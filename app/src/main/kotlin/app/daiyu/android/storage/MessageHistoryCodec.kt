package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistorySegment
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stable v1 representation for the provider history attached to a message.
 * The original four keys accept optional created_at and reported_reasoning metadata.
 * Unknown time and absent reported text are omitted, retaining exact legacy encodings.
 * Reported text is display data, never synthesized provider protocol or body content.
 */
object MessageHistoryCodec {
    internal const val MAX_BLOCKS = 10_000
    internal const val FIELD_LIMIT = 4 * 1024 * 1024

    // Only measured against the original, exact String. Shorter inputs fit
    // even at three bytes/unit. Preserve Utf8Payload's lone-surrogate policy.
    internal fun longFieldBytes(value: String): Long? = if (value.length <= FIELD_LIMIT / 3) null
        else app.daiyu.android.context.Utf8Payload.byteCount(value, Long.MAX_VALUE)

    internal fun checkFieldBytes(bytes: Long?) {
        require(bytes == null || bytes <= FIELD_LIMIT) { "备份超过字节上限" }
    }

    fun encode(segments: List<MessageHistorySegment>): JSONArray = encode(segments, null)

    internal fun encode(segments: List<MessageHistorySegment>, reuse: ScreenHistoryReceiptReuse?): JSONArray {
        segments.forEach { validateSegment(it, reuse) }
        return encodedRows(segments)
    }

    // Only a proposed wire representation, never a validation result. The
    // caller has to prove the entire SQL column and decode the row afresh.
    internal fun adjacentCandidate(previous: MessageHistorySegment, id: String): JSONArray? {
        if (previous.role != Message.ASSISTANT_ROLE || previous.reportedReasoning.isNotEmpty() ||
            id.isBlank() || id.length > 200 || previous.protocolItems.size > 32) return null
        val block = previous.blocks.singleOrNull() ?: return null
        val size = when (block) {
            is MessageBlock.Text -> block.text.length
            is MessageBlock.Tool -> block.result?.length ?: 0
            else -> 0
        }
        if (size < SQLiteText.CHUNK_BYTES) return null
        return encodedRows(listOf(previous.copy(messageId = MessageId(id))))
    }

    private fun encodedRows(segments: List<MessageHistorySegment>): JSONArray {
        return JSONArray().apply {
            segments.forEach { segment ->
                put(JSONObject()
                    .put("message_id", segment.messageId.value)
                    .put("role", segment.role)
                    .put("blocks", encodeBlocks(segment.blocks))
                    .put("protocol", JSONArray(segment.protocolItems)).also {
                        MessageTimeCodec.write(it, segment.createdAt)
                        if (segment.reportedReasoning.isNotEmpty()) it.put("reported_reasoning", JSONArray().apply {
                            segment.reportedReasoning.forEach { reported ->
                                put(ReportedReasoningCodec.encode(reported))
                            }
                        })
                    })
            }
        }
    }

    fun decode(array: JSONArray): List<MessageHistorySegment> = decode(array, null)

    internal fun decode(array: JSONArray, reuse: ScreenHistoryReceiptReuse?): List<MessageHistorySegment> {
        return List(array.length()) { decodeSegment(array.getJSONObject(it), reuse) }
    }

    internal fun read(source: java.io.Reader, reuse: ScreenHistoryReceiptReuse?,
        scratch: HistoryStringReader.Scratch = HistoryStringReader.Scratch()): List<MessageHistorySegment> {
        // Each allowed history string is either an identity/metadata field,
        // reported text (<= 2M units) or subject to the 4 MiB UTF-8 limit.
        // One UTF-16 unit costs at least one byte. Reject impossible fields
        // before joining, without imposing this bound on checkpoint/SQL text.
        return HistoryStringReader(source, scratch, FIELD_LIMIT).use { input ->
            readSegments(input, reuse)
        }
    }

    private fun readSegments(input: HistoryStringReader, reuse: ScreenHistoryReceiptReuse?): List<MessageHistorySegment> {
        val restore = input::restore
        val reader = com.google.gson.stream.JsonReader(input).apply { strictness = com.google.gson.Strictness.STRICT }
        reader.beginArray()
        val segments = buildList {
            while (reader.hasNext()) {
                if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
                val row = app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE, restore) as? JSONObject
                    ?: error("历史片段须为对象")
                add(decodeSegment(row, reuse))
            }
        }
        reader.endArray()
        require(reader.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT) { "历史片段须为完整JSON" }
        input.finish()
        return segments
    }

    internal fun decodeSegment(value: JSONObject, reuse: ScreenHistoryReceiptReuse?): MessageHistorySegment {
        // All four required keys are read below, including when optional fields
        // are present. Count only known optionals; an extra key cannot replace one.
        val required = value.length() - (if (value.has(MessageTimeCodec.FIELD)) 1 else 0) -
            (if (value.has("reported_reasoning")) 1 else 0)
        require(required == 4)
        val id = text(value, "message_id")
        val role = text(value, "role")
        val blocks = value.getJSONArray("blocks")
        val protocol = value.getJSONArray("protocol")
        require(blocks.length() <= MAX_BLOCKS && protocol.length() <= 10_000)
        val protocolItems = List(protocol.length()) { (protocol.get(it) as? String)
            ?: error("历史协议项须为文本") }
        return MessageHistorySegment(MessageId(id), role, decodeBlocks(blocks), protocolItems,
            createdAt = MessageTimeCodec.read(value),
            reportedReasoning = if (!value.has("reported_reasoning")) emptyList() else {
                val reported = value.getJSONArray("reported_reasoning")
                require(reported.length() in 1..1024)
                List(reported.length()) { index ->
                    ReportedReasoningCodec.decode(reported.getJSONObject(index))
                }
            }).also { validateSegment(it, reuse) }
    }

    /** Validate both the regular message identity and its optional history projection. */
    fun validate(message: Message) = validate(message, null)

    internal fun validate(message: Message, reuse: ScreenHistoryReceiptReuse?) {
        require(message.id.value.isNotBlank() && message.id.value.length <= 200)
        require(message.conversationId.value.isNotBlank() && message.conversationId.value.length <= 200)
        require(message.runId.value.isNotBlank() && message.runId.value.length <= 200)
        require(message.role == "user" || message.role == "assistant")
        MessageHistory.validateOwner(message)
        message.historySegments.forEach { validateSegment(it, reuse) }
    }

    internal fun validateSegment(segment: MessageHistorySegment, reuse: ScreenHistoryReceiptReuse? = null) {
        MessageHistory.validateSegment(segment)
        require(segment.blocks.size <= MAX_BLOCKS && segment.protocolItems.size <= 10_000)
        fun field(value: String) {
            if (value.length > FIELD_LIMIT / 3) app.daiyu.android.context.Utf8Payload.byteCount(value, FIELD_LIMIT.toLong())
        }
        val blocks = segment.blocks
        if (blocks is ColdHistoryList<*>) blocks.validateBlocks(::field)
        else blocks.forEach { block -> when (block) {
            is MessageBlock.Text -> field(block.text)
            is MessageBlock.Video, is MessageBlock.Image -> Unit
            is MessageBlock.Tool -> { field(block.invocation.arguments); block.result?.let(::field) }
        } }
        // Both immutable item sizes already fit even at three bytes per unit;
        // don't materialize an escaped copy just to look up the identical proof.
        if (reuse?.provesSecond(segment) == true) return
        val items = segment.protocolItems
        val cold = items as? ColdHistoryList<*>
        if (cold == null) items.forEach(::field) else cold.validateProtocol(::field)
        for (index in items.indices) {
            // Avoid evaluating *any* unrelated long getters just to find a
            // receipt. The full protocol/tool predicate is still mandatory.
            if ((cold?.protocolUnits(index) ?: items[index].length) > 1_000_000) {
                SendHistoryRead.checkInterrupted()
                fun proof() = app.daiyu.android.model.ScreenToolImageInput.boundedHistoryReceipt(
                    segment.protocolItems, segment.blocks, index).also { SendHistoryRead.checkInterrupted() }
                require(reuse?.validate(segment.protocolItems, segment.blocks, index, ::proof) ?: proof()) {
                    "历史协议项超过大小上限"
                }
            }
        }
    }

    private fun encodeBlocks(blocks: List<MessageBlock>) = JSONArray().apply {
        blocks.forEach { block -> put(when (block) {
            is MessageBlock.Text -> JSONObject().put("type", "text").put("item", block.itemId).put("text", block.text)
            is MessageBlock.Video -> MessageVideoBlockCodec.encodeBlock(block)
            is MessageBlock.Image -> MessageImageReferenceCodec.encodeBlock(block)
            is MessageBlock.Tool -> JSONObject().put("type", "tool").put("id", block.invocation.id.value)
                .put("name", block.invocation.name).put("arguments", block.invocation.arguments)
                .put("result", block.result ?: JSONObject.NULL)
        }) }
    }

    private fun decodeBlocks(array: JSONArray): List<MessageBlock> =
        List(array.length()) { decodeBlock(array.getJSONObject(it)) }

    internal fun decodeBlock(block: JSONObject): MessageBlock = when (text(block, "type")) {
        "video" -> MessageVideoBlockCodec.decodeBlock(block)
        "image" -> MessageImageReferenceCodec.decodeBlock(block)
        "text" -> {
            require(block.length() == 3 && block.has("item") && block.has("text"))
            MessageBlock.Text(text(block, "item"), text(block, "text"))
        }
        "tool" -> {
            require(block.length() == 5 && block.has("id") && block.has("name") &&
                    block.has("arguments") && block.has("result"))
            MessageBlock.Tool(ToolInvocation(ToolCallId(text(block, "id")), text(block, "name"), text(block, "arguments")),
                if (block.isNull("result")) null else text(block, "result"))
        }
        else -> error("不支持的历史块")
    }

    private fun text(value: JSONObject, key: String): String = (value.get(key) as? String)
        ?: error("历史字段须为文本: $key")
}
