package app.daiyu.android.model

import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ToolOutput
import app.daiyu.android.model.reconnect.ModelRequestRetry
import org.json.JSONArray
import org.json.JSONObject

/** One owner per serialized model session. Constructor and append take ownership
 * of their JSON containers. The initial rows are never part of ProtocolOutput.
 * Only read-only receipt/attachment checks may borrow sourceRows. All request
 * mutations operate on detached containers with shared immutable strings. */
internal class SessionTranscript(val sourceRows: JSONArray) {
    private val initialSize = sourceRows.length()
    // A generated row already owns its immutable tool output. Keep that single
    // copy through preflight, approval, send and any failures. A protocol sink
    // (including background checkpoints) still gets an independent List<String>.
    private class Entry(var raw: String?, val length: Long?)
    private val items = ArrayList<Entry>()

    fun requestRows(): JSONArray = RequestBodyMerge.copyArray(sourceRows)
    fun protocolItems(): List<String> = items.mapIndexed { index, entry ->
        entry.raw ?: run {
            val row = sourceRows.getJSONObject(initialSize + index)
            ProtocolJson.encode(row, entry.length ?: ProtocolJson.length(row)).also { entry.raw = it }
        }
    }

    fun append(row: JSONObject, raw: String? = null, length: Long? = null) {
        sourceRows.put(row)
        items.add(Entry(raw, length))
    }

    /** Keep the original mark across repeated failures. Rewind only speculative
     * rows; emitted protocol snapshots and the runner's durable history are separate. */
    fun capture(retry: ModelRequestRetry, outputs: List<ToolOutput>, restoreState: () -> Unit) {
        val mark = items.size
        retry.capture(outputs) {
            check(sourceRows.length() == initialSize + items.size && mark <= items.size)
            while (items.size > mark) {
                sourceRows.remove(sourceRows.length() - 1)
                items.removeAt(items.lastIndex)
            }
            restoreState()
        }
    }
}

// The common plain-message shape can lend its immutable text directly to the wire tree.
internal fun List<MessageBlock>.requestText(): String =
    (singleOrNull() as? MessageBlock.Text)?.text ?: filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }

/** Replay the common single-result envelope without decoding a second giant
 * String. The independently decoded tool block is NOT an authority: compare
 * every character, including key order, escaping, ID and (Gemini) name. Other
 * spellings, grouped results or extra fields go through the original parser. */
internal fun List<MessageBlock>.borrowReceipt(raw: String, protocol: ProviderProtocol): JSONObject? {
    if (raw.length < 32 * 1024) return null
    val marker = when (protocol) {
        ProviderProtocol.RESPONSES -> "\"function_call_output\""
        ProviderProtocol.MESSAGES -> "\"tool_result\""
        ProviderProtocol.CHAT_COMPLETIONS -> "\"tool_call_id\""
        ProviderProtocol.GEMINI -> "\"functionResponse\""
        else -> return null
    }
    if (!raw.contains(marker)) return null
    val block = singleOrNull { it is MessageBlock.Tool && (it.result?.length ?: 0) >= 16 * 1024 }
        as? MessageBlock.Tool ?: return null
    val result = block.result ?: return null
    if (result.length > raw.length) return null
    val id = block.invocation.id.value
    val candidate = when (protocol) {
        ProviderProtocol.RESPONSES -> JSONObject().put("type", "function_call_output").put("call_id", id).put("output", result)
        ProviderProtocol.MESSAGES -> MessagesRequest.message("user", JSONArray().put(MessagesRequest.result(id, result)))
        else -> NativeCompletionRequest.result(protocol, id, block.invocation.name, result)
    }
    var offset = 0
    object : ModelJson() {
        override fun append(text: String, start: Int, end: Int) {
            if (offset >= 0) offset = if (raw.regionMatches(offset, text, start, end - start)) offset + (end - start) else -1
        }
    }.write(candidate)
    if (offset != raw.length) return null
    MessagesRequest.validateObjectSyntax(raw)
    return MessagesRequest.validateObject(candidate, MessagesRequest.MAX_MESSAGE_CONTAINER_DEPTH)
}
