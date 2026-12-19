package app.daiyu.android.context

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import org.json.JSONArray
import org.json.JSONObject

internal data class ArchiveDirectoryEntry(val id: String, val created: Long, val active: Boolean)

/** One hit per original archive offset, never one per occurrence. No protocol, reasoning,
 * media, sidecar or full tool payload is serialized for the index. */
internal class ArchiveFilter(
    private val keyword: String? = null,
    private val role: String? = null,
    private val messageId: String? = null,
    private val toolCallId: String? = null,
    private val fromMs: Long? = null,
    private val toMs: Long? = null
) {
    init {
        require(role == null || role == Message.USER_ROLE || role == Message.ASSISTANT_ROLE)
        require(fromMs == null || toMs == null || fromMs <= toMs)
    }

    fun entry(row: Message, offset: Int): JSONObject? {
        match(row.id.value, row.role, row.createdAt, row.blocks)?.let { return it.put("offset", offset) }
        // A physical archive row can also own supplemental user messages. Do not combine
        // the role/time of one segment with the text of another, or renumber the raw page.
        row.historySegments.forEachIndexed { ordinal, segment ->
            val time = segment.createdAt ?: row.createdAt.takeIf { segment.messageId == row.id }
            match(segment.messageId.value, segment.role, time, segment.blocks)?.let {
                return it.put("offset", offset).put("segment_index", ordinal)
            }
        }
        return null
    }

    private fun match(id: String, actualRole: String, time: Long?, blocks: List<MessageBlock>): JSONObject? {
        if (messageId != null && messageId != id || role != null && role != actualRole) return null
        if (fromMs != null && (time == null || time < fromMs)) return null
        if (toMs != null && (time == null || time > toMs)) return null
        val calls = JSONArray()
        var moreCalls = false
        var preview: String? = null
        fun consider(text: String?) {
            if (preview != null || text.isNullOrEmpty()) return
            val hit = if (keyword == null) 0 else text.indexOf(keyword, ignoreCase = true)
            if (hit < 0) return
            var start = maxOf(0, hit - 40)
            if (start > 0 && text[start].isLowSurrogate()) start--
            var end = start + minOf(256, text.length - start)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            preview = text.substring(start, end)
        }
        for (block in blocks) when (block) {
            is MessageBlock.Text -> if (toolCallId == null) consider(block.text)
            is MessageBlock.Tool -> {
                val call = block.invocation
                if (toolCallId != null && toolCallId != call.id.value) continue
                if (calls.length() < 4) {
                    require(call.id.value.length <= ArchiveCodec.MAX_ID_LENGTH)
                    calls.put(call.id.value)
                } else moreCalls = true
                consider(call.name)
                consider(call.arguments)
                consider(block.result)
            }
            is MessageBlock.Image, is MessageBlock.Video -> Unit
        }
        if (toolCallId != null && calls.length() == 0) return null
        if (keyword != null && preview == null) return null
        require(id.isNotBlank() && id.length <= ArchiveCodec.MAX_ID_LENGTH)
        require(actualRole == Message.USER_ROLE || actualRole == Message.ASSISTANT_ROLE)
        return JSONObject().put("message_id", id).put("role", actualRole).put("created_at_ms", time ?: JSONObject.NULL)
            .put("preview", preview ?: "").put("tool_call_ids", calls).apply {
                if (moreCalls) put("more_tool_calls", true)
            }
    }
}
