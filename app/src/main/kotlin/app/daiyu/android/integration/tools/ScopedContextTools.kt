package app.daiyu.android.integration.tools

import app.daiyu.android.context.ContextRegistry
import app.daiyu.android.context.ContextRegistryScope
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.tools.*
import org.json.JSONObject

/** Only a host-created scoped model adapter enters the central registry. No local/write route. */
internal object ScopedContextTools {
    fun create(registry: ContextRegistry, scope: ContextRegistryScope,
        runId: RunId, preparedArchiveId: String?): List<RegisteredTool> {
        val conversationId = scope.conversationId
        val adapter = registry.forModel(scope).forRun(runId)
        val schemas = adapter.schemas
        return (0 until schemas.length()).mapNotNull { index ->
            val source = schemas.getJSONObject(index)
            val name = source.getString("name")
            val hint = when (name) {
                "context_archive_page" -> {
                    if (preparedArchiveId == null || !scope.allowsArchive(conversationId)) return@mapNotNull null
                    "；默认不要因上下文压缩而回读；仅在摘要缺少必要事实、存在冲突或确需精确原文时读取；省略archive_id时读取宿主本轮准备的档案；显式ID仍按原授权校验"
                }
                "read_compacted_history" -> {
                    if (!scope.allowsArchive(conversationId)) return@mapNotNull null
                    "默认不要因上下文压缩而回读；仅在摘要缺少必要事实、存在冲突或确需精确原文时读取最小范围。档案可能是累积前缀，优先查最新引用；archive_id 可带 context-checkpoint:。" +
                        "筛选页即使为空也按 next_offset 续查；回读时只传 archive_id、index 命中的 offset 和 limit=1"
                }
                "context_usage" -> "；省略branch_id时使用当前会话；两个ID均省略时读取本轮任务；" +
                    "仅提供branch_id时读取该会话总量；显式run_id仍按原授权校验；零条回执不代表零消耗，不用估算补齐"
                else -> error("unsupported_context_tool")
            }
            check(source.getString("sideEffect") == "none")
            val pagination = if (name == "context_usage") "" else
                "；回执按字节分页，续读传 next_offset 到 offset；若有 next_fragment_offset，同时传入 fragment_offset。" +
                    "message_fragment.text 是同一条消息的原始 JSON 片段，按 fragment_offset 依次拼接，不能当成独立消息。"
            val definition = ToolDefinition(name, 1, source.getString("description") + hint + pagination,
                "context.read.$name", ToolEffect.READ_ONLY,
                schema(source.getJSONObject("parameters"), when (name) {
                    "context_usage" -> "branch_id"
                    "context_archive_page" -> "archive_id"
                    else -> ""
                }))
            object : RegisteredTool {
                override val definition = definition
                override fun prepare(arguments: ToolArguments): PreparedTool {
                    val resolved = JSONObject(arguments.canonicalJson())
                    when (name) {
                        "context_usage" -> if (!resolved.has("branch_id")) {
                            resolved.put("branch_id", conversationId.value)
                            if (!resolved.has("run_id")) resolved.put("run_id", runId.value)
                        }
                        "context_archive_page" -> if (!resolved.has("archive_id")) {
                            resolved.put("archive_id", checkNotNull(preparedArchiveId))
                        }
                    }
                    val canonical = resolved.toString()
                    return PreparedTool {
                        val result = adapter.execute(name, JSONObject(canonical))
                        if (result.opt("ok") !is Boolean) ExecutionReceipt.Unknown("invalid_backend_receipt")
                        else ExecutionReceipt.Confirmed(result.toString(), isError = !result.getBoolean("ok"))
                    }
                }
            }
        }
    }

    private fun schema(source: JSONObject, defaultedField: String): ToolSchema {
        fun keys(value: JSONObject) = value.keys().asSequence().toSet()
        require(keys(source) == setOf("type", "properties", "required", "additionalProperties"))
        require(source.getString("type") == "object" && source.get("additionalProperties") == false)
        val properties = source.getJSONObject("properties")
        val required = source.getJSONArray("required").let { array ->
            (0 until array.length()).map { array.getString(it) }.toSet()
        }
        require(required.all { properties.has(it) })
        return ToolSchema(keys(properties).sorted().map { name ->
            val field = properties.getJSONObject(name)
            val type = when (field.getString("type")) {
                "string" -> {
                    require(keys(field).all { it == "type" || it == "enum" })
                    val choices = if (!field.has("enum")) emptySet() else field.getJSONArray("enum").let { values ->
                        require(values.length() > 0)
                        (0 until values.length()).map { values.getString(it) }.toSet()
                    }
                    ArgumentType.Text(maxLength = 200, minimumLength = 1, choices = choices)
                }
                "integer" -> {
                    require(keys(field).all { it in setOf("type", "minimum", "maximum") })
                    ArgumentType.Integer(if (field.has("minimum")) field.getLong("minimum") else 0,
                        if (field.has("maximum")) field.getLong("maximum") else Int.MAX_VALUE.toLong())
                }
                else -> error("unsupported_context_schema")
            }
            ArgumentField(name, type, required = name in required && name != defaultedField)
        })
    }
}
