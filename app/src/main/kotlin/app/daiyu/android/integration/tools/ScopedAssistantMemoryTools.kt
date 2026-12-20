package app.daiyu.android.integration.tools

import app.daiyu.android.assistants.*
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.tools.*
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Host supplies the SAME frozen context used by the model and the run's live authority check.
 * No assistant selector, file path or caller-selected revision is exposed.
 * Parent registers these only in that run's private catalog, never a process-global registry.
 */
internal object ScopedAssistantMemoryTools {
    const val READ = "assistant.memory.read"
    const val WRITE = "assistant.memory.write"
    fun create(context: AssistantRunContext, isActive: () -> Boolean): List<RegisteredTool> {
        val port = context.memoryReadPort ?: return emptyList()
        if (!context.memoryEnabled || !isActive()) return emptyList()
        val writer = context.memoryWritePort
        val entryHint = if (writer?.canDelete == true)
            "search 返回 line_offset；用它作为 read 的 offset 可从目标行开始核对。entries 中 line 为本页行号（从1开始），entry_id 是本轮短编号。" else ""
        val budget = ArgumentField("max_bytes", ArgumentType.Integer(1, AssistantMemoryLimits.READ_BYTES.toLong()), required = false)
        val reads = listOf("assistant_memory_read", "assistant_memory_search").map { name ->
            object : RegisteredTool {
                override val definition = ToolDefinition(name, 1,
                    "只读本轮助手 ${port.assistantId} 的记忆，初始修订 ${port.revision}；本轮写入成功后按新修订读取，外部变更拒绝，不切换助手。" +
                        "offset为UTF-16字符偏移，max_bytes为UTF-8字节上限，search为字面子串。" + entryHint + AssistantMemoryLimits.COMMON_POLICY,
                    READ, ToolEffect.READ_ONLY, ToolSchema(if (name == "assistant_memory_read") listOf(
                        ArgumentField("offset", ArgumentType.Integer(0, AssistantAssets.MAX_MEMORY_BYTES.toLong()), required = false), budget)
                    else listOf(ArgumentField("query", ArgumentType.Text(maxLength = AssistantMemoryLimits.QUERY_CHARS, minimumLength = 1)),
                        ArgumentField("max_hits", ArgumentType.Integer(1, AssistantMemoryLimits.SEARCH_HITS.toLong()), required = false), budget)))
                override fun prepare(arguments: ToolArguments): PreparedTool = PreparedTool.guardedRead(checkReplay = { payload ->
                    if (!isActive()) ExecutionReceipt.NotExecuted("assistant_memory_run_closed")
                    else try {
                        port.requireCurrentRevision()
                        when {
                            !isActive() -> ExecutionReceipt.NotExecuted("assistant_memory_run_closed")
                            JSONObject(payload).optString("revision") != port.revision ->
                                ExecutionReceipt.NotExecuted("assistant_memory_revision_conflict")
                            else -> null
                        }
                    } catch (_: AssistantMemoryRevisionConflict) {
                        ExecutionReceipt.NotExecuted("assistant_memory_revision_conflict")
                    } catch (_: AssistantMemoryUnavailable) {
                        ExecutionReceipt.NotExecuted("assistant_memory_unavailable")
                    }
                }) {
                    if (!isActive()) ExecutionReceipt.NotExecuted("assistant_memory_run_closed")
                    else try {
                        val maxBytes = if (arguments.contains("max_bytes")) arguments.integer("max_bytes").toInt() else AssistantMemoryLimits.READ_BYTES
                        val readRevision: String
                        val result = if (name == "assistant_memory_read") {
                            val slice = port.read(if (arguments.contains("offset")) arguments.integer("offset").toInt() else 0, maxBytes)
                            readRevision = slice.revision
                            JSONObject().put("offset", slice.offset).put("next_offset", slice.nextOffset ?: JSONObject.NULL)
                                .put("content", slice.content).put("truncated", slice.truncated).apply {
                                    if (writer?.canDelete == true) put("entries", JSONArray().apply {
                                        slice.entries.forEach { ref ->
                                            put(JSONObject().put("line", ref.line).put("offset", ref.offset).put("entry_id", ref.entryId))
                                        }
                                    })
                                }
                        } else {
                            val found = port.search(arguments.text("query"),
                                if (arguments.contains("max_hits")) arguments.integer("max_hits").toInt() else AssistantMemoryLimits.SEARCH_HITS, maxBytes)
                            readRevision = found.revision
                            JSONObject().put("hits", JSONArray().apply { found.hits.forEach {
                                put(JSONObject().put("offset", it.offset).put("line_offset", it.lineOffset).put("content", it.content))
                            } }).put("truncated", found.truncated)
                        }
                        if (!isActive()) ExecutionReceipt.NotExecuted("assistant_memory_run_closed")
                        else if (readRevision != port.revision) failure("assistant_memory_revision_conflict")
                        else {
                            val payload = result.put("ok", true).put("assistant_id", port.assistantId)
                                .put("revision", readRevision).toString()
                            if (payload.toByteArray(Charsets.UTF_8).size > 64 * 1024) failure("assistant_memory_result_too_large")
                            else ExecutionReceipt.Confirmed(payload)
                        }
                    } catch (_: AssistantMemoryRevisionConflict) { failure("assistant_memory_revision_conflict") }
                    catch (_: AssistantMemoryUnavailable) { failure("assistant_memory_unavailable") }
                    catch (_: IllegalArgumentException) { failure("assistant_memory_invalid_read") }
                    catch (_: Exception) { failure("assistant_memory_read_failed") }
                }
            }
        }
        if (writer == null) return reads
        val tools = reads + appendTool(writer, isActive)
        return if (writer.canDelete) tools + deleteTool(writer, isActive) else tools
    }

    // Keep only the revision and full target identity, never the old memory or replacement.
    // After a commit, an exact replay must still present the original effect to the ledger.
    private data class MutationTarget(val revision: String, val identity: String? = null)
    private abstract class MutationTool : CallScopedTool {
        private val executed = ConcurrentHashMap<ToolCallId, MutationTarget>()
        fun previous(id: ToolCallId?): MutationTarget? = id?.let { executed[it] }
        fun bind(id: ToolCallId, target: MutationTarget) { executed.putIfAbsent(id, target) }
    }

    private fun appendTool(port: AssistantMemoryWritePort, isActive: () -> Boolean): RegisteredTool = object : MutationTool() {
        override val definition = ToolDefinition("assistant_memory_write", 1,
            "向当前助手的本轮记忆修订追加一条长期偏好或事实；不覆盖原文。" + AutomaticMemoryPolicy.MODEL_POLICY,
            WRITE, ToolEffect.WRITE, ToolSchema(listOf(
                ArgumentField("content", ArgumentType.Text(maxLength = AutomaticMemoryPolicy.MAX_ENTRY_CHARS, minimumLength = 1)),
                ArgumentField("purpose", ArgumentType.Text(maxLength = 32, choices = AutomaticMemoryPolicy.kinds)),
            )))

        override fun prepareForCall(arguments: ToolArguments, callId: ToolCallId?): PreparedTool {
            val text = arguments.text("content")
            val kind = arguments.text("purpose")
            val entry = AutomaticMemoryPolicy.entry(text, kind)
            val target = previous(callId) ?: MutationTarget(port.revision)
            val effect = WriteEffect("assistant-memory", "append", port.assistantId,
                JSONObject().put("revision", target.revision).put("entry", entry).toString())
            return preparedMutation(effect, target, isActive) { active -> port.append(text, kind, target.revision, active) }
        }
    }

    private fun deleteTool(port: AssistantMemoryWritePort, isActive: () -> Boolean): RegisteredTool = object : MutationTool() {
        override val definition = ToolDefinition("assistant_memory_delete", 1,
            "删除或更新当前助手的一条记忆。原样复制本轮 assistant_memory_read 返回的 entries[].entry_id（含 m 前缀），不要传行号、偏移或自行拼接；" +
                "只支持完整的单行「- 」列表项；可选 replacement 为更新后的单行纯文本（不含列表前缀），省略即删除。" +
                AutomaticMemoryPolicy.DELETE_POLICY + AutomaticMemoryPolicy.MODEL_POLICY,
            WRITE, ToolEffect.WRITE, ToolSchema(listOf(
                ArgumentField("entry_id", ArgumentType.Text(maxLength = 48, minimumLength = 1)),
                ArgumentField("replacement", ArgumentType.Text(maxLength = AutomaticMemoryPolicy.MAX_ENTRY_CHARS,
                    minimumLength = 1), required = false),
            )))

        override fun prepareForCall(arguments: ToolArguments, callId: ToolCallId?): PreparedTool {
            val id = arguments.text("entry_id")
            val replacement = if (arguments.contains("replacement")) arguments.text("replacement") else null
            // Keep the pre-handle effect key across runs, so a new label cannot bypass an
            // unknown receipt. Unissued labels must not match even a legacy confirmed key.
            val target = previous(callId) ?: MutationTarget(port.revision, port.handles?.identity(id))
            val identity = target.identity
            val change = JSONObject().put("revision", target.revision).apply {
                if (identity == null) put("invalid_entry_id", id) else put("entry_id", identity)
            }
            if (replacement != null) change.put("entry", AutomaticMemoryPolicy.entry(replacement, "durable_fact"))
            val effect = WriteEffect("assistant-memory", if (replacement == null) "delete" else "replace",
                port.assistantId, change.toString())
            return preparedMutation(effect, target, isActive) { active ->
                port.delete(id, replacement, identity, target.revision, active)
            }
        }
    }

    private fun MutationTool.preparedMutation(effect: WriteEffect, target: MutationTarget, isActive: () -> Boolean,
        commit: (() -> Boolean) -> AssistantMemorySnapshot): PreparedTool =
        PreparedTool.approvedWrite(effect,
            // A later explicit call can target restored content. UNKNOWN still blocks by full effect.
            repeatConfirmed = true,
            approve = { execution ->
                if (!isActive() || execution.cancelled()) null
                else TaskAuthorization(execution.authorization.sessionId, execution.authorization.taskId, setOf(effect))
            },
            admit = { if (isActive()) null else ExecutionReceipt.NotExecuted("assistant_memory_run_closed") },
        ) { execution ->
            try {
                bind(execution.invocation.id, target)
                val saved = commit { isActive() && !execution.cancelled() }
                ExecutionReceipt.Confirmed(JSONObject().put("ok", true).put("operation", effect.operation).put("revision", saved.revision).toString())
            } catch (input: ToolInputRejected) {
                ExecutionReceipt.NotExecuted(input.reason.code)
            } catch (rejected: AssistantMemoryWriteRejected) {
                ExecutionReceipt.NotExecuted(rejected.code)
            } catch (_: AssistantMemoryRevisionConflict) {
                ExecutionReceipt.NotExecuted("assistant_memory_revision_conflict")
            } catch (_: AssistantMemoryUnavailable) {
                ExecutionReceipt.NotExecuted("assistant_memory_unavailable")
            }
        }

    private fun failure(code: String) = ExecutionReceipt.Confirmed(
        JSONObject().put("ok", false).put("error", code).toString(), isError = true)
}
