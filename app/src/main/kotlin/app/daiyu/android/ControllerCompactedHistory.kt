package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.storage.SQLiteRuntimeStore

/** Only the exact persisted input of this live run can authorize a summary or a trimmed owner.
 * Archive IDs, message prefixes and caller-supplied rewrites confer no authority. */
internal fun matchesCompactedRunHistory(db: SQLiteDatabase, parent: Message, raw: List<Message>): Boolean {
    check(db.inTransaction())
    val checkpoint = SQLiteRuntimeStore.readCheckpointSnapshot(db, parent.id.value) ?: return false
    if (checkpoint.message.id != parent.id || checkpoint.message.runId != parent.runId ||
        checkpoint.message.conversationId != parent.conversationId || checkpoint.message.status != RunStatus.RUNNING ||
        raw.any { it.conversationId != parent.conversationId }) return false
    val live = db.rawQuery("SELECT conversation_id,run_id,role,status FROM messages WHERE id=?",
        arrayOf(parent.id.value)).use { c -> c.moveToFirst() &&
        c.getString(0) == parent.conversationId.value && c.getString(1) == parent.runId.value &&
        c.getString(2) == Message.ASSISTANT_ROLE && c.getString(3) == RunStatus.RUNNING.name }
    if (!live) return false
    fun normalized(rows: List<Message>): List<Message> = MessageHistory.expand(ModelHistory.project(rows)).map { row ->
        if (row.id == parent.id && row.role == Message.ASSISTANT_ROLE)
            row.copy(status = RunStatus.COMPLETED, error = null) else row
    }.let { rows ->
        val last = rows.lastOrNull()
        if (last?.id == parent.id && last.role == Message.ASSISTANT_ROLE && last.blocks.isEmpty() &&
            last.protocolItems.isEmpty() && last.reportedReasoning.isEmpty()) rows.dropLast(1) else rows
    }
    val hasTrustedSummary = normalized(raw).any { row ->
        val summaryId = row.id.value
        if (row.role != Message.USER_ROLE || row.status != RunStatus.COMPLETED || row.error != null ||
            !summaryId.startsWith("summary-") || row.runId.value != summaryId ||
            row.protocolItems.isNotEmpty() || row.historySegments.isNotEmpty() || row.blocks.size != 1) return@any false
        val text = row.blocks.single() as? MessageBlock.Text ?: return@any false
        text.itemId == "summary" &&
            app.daiyu.android.context.SummaryCheckpoint.unframe(text.text) != null
    }
    return hasTrustedSummary && normalized(raw) == normalized(checkpoint.history)
}

/** A cut can retain only some segments of an assistant owner. Repack those exact logical rows
 * without resurrecting its archived prefix; expand(result) must remain byte-for-byte equivalent. */
internal fun retainedVideoModelRows(source: List<Message>): List<Message> {
    val logical = MessageHistory.expand(source)
    val result = mutableListOf<Message>()
    var index = 0
    while (index < logical.size) {
        val row = logical[index]
        val last = logical.indexOfLast { it.conversationId == row.conversationId && it.id == row.id }
        if (last == index) {
            result += row
            index++
        } else {
            require(row.role == Message.ASSISTANT_ROLE)
            val segments = logical.subList(index, last + 1)
            require(segments.all { it.conversationId == row.conversationId && it.runId == row.runId &&
                (it.role == Message.USER_ROLE || it.role == Message.ASSISTANT_ROLE && it.id == row.id) })
            // Keep the final payload, but anchor SegmentTimes to the first retained reply.
            // The last row may be a later continuation after a dated supplement.
            result += logical[last].copy(createdAt = row.createdAt, historySegments = segments.map {
                MessageHistorySegment(it.id, it.role, it.blocks, it.protocolItems,
                    createdAt = it.createdAt, reportedReasoning = it.reportedReasoning)
            })
            index = last + 1
        }
    }
    check(MessageHistory.expand(result) == logical) { "video_retained_projection_changed" }
    return physicalVideoHistoryCopy(result)
}
