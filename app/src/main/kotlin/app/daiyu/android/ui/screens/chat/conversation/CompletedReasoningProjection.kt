package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.RunStatus
import org.json.JSONObject

/** Read-only compatibility for the old stream-ID/final-ID pair within one source segment. */
internal fun normalizeCompletedReasoning(message: Message, readProtocol: (String) -> JSONObject = ::JSONObject): Message {
    if (message.role != Message.ASSISTANT_ROLE || message.status != RunStatus.COMPLETED || message.reportedReasoning.size < 2 ||
        message.protocolItems.isEmpty() || message.reportedReasoning.any { it.activeSinceNanos != null }) return message
    if (message.reportedReasoning.map { it.itemId }.distinct().size != message.reportedReasoning.size) return message
    // Most completed replies have independent reasoning entries. Only an exact candidate
    // for the old stream-ID/final-ID pair justifies decoding the stored provider protocol.
    val candidates = message.reportedReasoning.groupBy { it.text }.mapNotNull { (text, group) ->
        if (text.isBlank() || group.size != 2) return@mapNotNull null
        val timed = group.singleOrNull { it.elapsedMillis != null } ?: return@mapNotNull null
        val final = group.singleOrNull { it.elapsedMillis == null } ?: return@mapNotNull null
        val before = timed.blockOffset ?: return@mapNotNull null
        val after = final.blockOffset ?: return@mapNotNull null
        if (before !in 0..message.blocks.size || after !in before..message.blocks.size) return@mapNotNull null
        if (before != after && (after != before + 1 || after != message.blocks.size ||
                message.blocks[before] !is MessageBlock.Text)) return@mapNotNull null
        timed to final
    }
    if (candidates.isEmpty()) return message
    val protocol = try { message.protocolItems.map(readProtocol) } catch (_: Exception) { return message }
    val ids = protocol.map { it.optString("id") }
    val nonBlankIds = ids.filter(String::isNotBlank)
    if (nonBlankIds.distinct().size != nonBlankIds.size) return message
    fun matches(value: ReportedReasoning, id: String) = id.isNotBlank() &&
        (value.itemId == id || value.itemId.endsWith(":" + id))
    fun protocolIndex(value: ReportedReasoning): Int? = ids.indices.filter { matches(value, ids[it]) }.singleOrNull()
    val replacements = mutableMapOf<String, ReportedReasoning>()
    val removed = mutableSetOf<String>()
    for ((timed, final) in candidates) {
        if (ids.any { matches(timed, it) }) continue
        val position = protocolIndex(final) ?: continue
        val item = protocol[position]
        if (item.optString("type") != "reasoning") continue
        val summary = item.optJSONArray("summary") ?: continue
        val summaryText = (0 until summary.length()).mapNotNull { index ->
            summary.optJSONObject(index)?.takeIf { it.optString("type") == "summary_text" }?.optString("text")
        }.joinToString("")
        if (summaryText != timed.text) continue
        val before = checkNotNull(timed.blockOffset)
        val after = checkNotNull(final.blockOffset)
        if (before != after) {
            // Only the adjacent terminal answer may have arrived before the closing snapshot.
            val answer = message.blocks[before] as MessageBlock.Text
            val answerPosition = protocol.indices.filter {
                protocol[it].optString("type") == "message" && protocol[it].optString("id") == answer.itemId
            }.singleOrNull() ?: continue
            if (answerPosition != position + 1 || answerPosition != protocol.lastIndex ||
                protocol[answerPosition].optString("role") != Message.ASSISTANT_ROLE) continue
        }
        replacements[timed.itemId] = final.copy(elapsedMillis = timed.elapsedMillis, blockOffset = before)
        removed += final.itemId
    }
    if (replacements.isEmpty()) return message
    return message.copy(reportedReasoning = message.reportedReasoning.mapNotNull {
        if (it.itemId in removed) null else replacements[it.itemId] ?: it
    })
}
