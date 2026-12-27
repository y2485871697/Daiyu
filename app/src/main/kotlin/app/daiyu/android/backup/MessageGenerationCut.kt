package app.daiyu.android.backup

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.storage.StaticGenerationOutput
import org.json.JSONObject

/** Retire references cut out of authoritative history. Original assets and attempt tombstones stay. */
internal object MessageGenerationCut {
    data class Call(val conversation: String, val owner: String, val run: String, val id: String, val name: String)

    // Keep only identities. flatMap/filterIsInstance would materialize all cold results together.
    fun calls(history: Iterable<Message>): Set<Call> = buildSet {
        for (owner in history) {
            if (owner.role != Message.ASSISTANT_ROLE) continue
            fun collect(blocks: List<MessageBlock>) {
                for (block in blocks) if (block is MessageBlock.Tool) {
                    add(Call(owner.conversationId.value, owner.id.value, owner.runId.value,
                        block.invocation.id.value, block.invocation.name))
                }
            }
            if (owner.historySegments.isEmpty()) collect(owner.blocks)
            else for (segment in owner.historySegments) {
                if (segment.role == Message.ASSISTANT_ROLE) collect(segment.blocks)
            }
        }
    }

    private fun owners(history: List<Message>): Map<String, Message> {
        require(history.size <= BackupHistoryRows.MAX_ROWS)
        return history.associateBy { it.id.value }.also {
            require(it.size == history.size) { "Duplicate message identity" }
        }
    }

    fun call(row: JSONObject) = Call(row.getString("conversation_id"), row.getString("assistant_id"),
        row.getString("run_id"), row.getString("tool_call_id"), row.getString("tool_name"))
    fun call(output: StaticGenerationOutput) = output.destination.let {
        Call(it.conversationId, it.assistantMessageId, it.runId, it.toolCallId, it.toolName)
    }

    fun retain(db: SQLiteDatabase, id: ConversationId, before: List<Message>, after: List<Message>) {
        check(db.inTransaction())
        val generation = BackupGenerationCodec.export(db, id.value)
        val original = owners(before)
        val remaining = owners(after)
        val outputs = BackupGenerationCodec.validateCut(generation, original).outputs
        val static = StaticGenerationCodec.read(db, id.value)
        static.forEach { output ->
            val owner = original.getValue(output.destination.assistantMessageId)
            StaticGenerationCodec.validateDestination(output, staticMessageRows(listOf(owner)))
        }
        // Tombstones are never retired. Only output owners can lose a reference.
        val referenced = outputs.mapTo(mutableSetOf()) { it.getString("assistant_id") }
        static.mapTo(referenced) { it.destination.assistantMessageId }
        val retained = calls(referenced.mapNotNull { remaining[it] })
        val historical = BackupHistoryRows.history(db, "generation_output", id.value)
        val (expected, retired) = outputs.partition { call(it) in retained }
        retired.forEach { row ->
            val args = arrayOf(row.getString("operation_id"), row.getString("item_id"), row.get("output_index").toString())
            val deleted = if (BackupGenerationCodec.key(row) in historical)
                db.delete("neutral_backup_history", "kind='generation_output' AND identity=? AND owner_message_id=?",
                    arrayOf(BackupGenerationCodec.key(row), row.getString("assistant_id")))
            else db.delete("generation_outputs", "operation_id=? AND item_id=? AND output_index=?", args)
            check(deleted == 1) { "生成引用退役回执不匹配" }
        }
        static.filter { call(it) !in retained }.forEach {
            check(db.delete("neutral_backup_history", "kind=? AND identity=?",
                arrayOf(StaticGenerationCodec.KIND, it.identity)) == 1)
        }
        val actual = BackupGenerationCodec.export(db, id.value)
        check(BackupHistoryRows.rows(actual.getJSONArray("outputs")).map { it.toString() } == expected.map { it.toString() })
        check(actual.getJSONArray("attempts").toString() == generation.getJSONArray("attempts").toString())
        check(StaticGenerationCodec.read(db, id.value) == static.filter { call(it) in retained })
        BackupGenerationCodec.validateCut(actual, remaining)
    }

    fun verify(db: SQLiteDatabase, id: ConversationId, after: List<Message>) {
        BackupGenerationCodec.validateCut(BackupGenerationCodec.export(db, id.value), owners(after))
        StaticGenerationCodec.read(db, id.value)
    }
}
