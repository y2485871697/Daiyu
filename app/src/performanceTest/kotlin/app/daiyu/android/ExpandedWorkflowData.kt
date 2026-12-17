package app.daiyu.android

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import org.json.JSONObject

/** Display fixtures. Neither command nor output is passed to a terminal. */
internal object ExpandedWorkflowData {
    private val command = buildString {
        append("cd /workspace/offline-report && python3 - <<'PY'\n")
        append("from statistics import median\nfrom math import ceil\n")
        append("def summarize(group, frames):\n    times = sorted(frames)\n")
        append("    p95 = times[ceil(len(times) * 0.95) - 1]\n")
        append("    print(f'分组 {group:02d} | 帧数 {len(times):03d} | 中位数 {median(times):.1f} ms | P95 {p95:.1f} ms | 最长帧 {max(times):.1f} ms')\n")
        append("for group in range(48):\n    samples = [8 + (group + index) % 32 for index in range(128)]\n")
        append("    summarize(group, samples)\nPY\n")
    }
    private val output = (0..47).joinToString("\n", postfix = "\n") { group ->
        "分组 ${group.toString().padStart(2, '0')} | 帧数 128 | 中位数 23.5 ms | P95 38.0 ms | 最长帧 39.0 ms"
    }
    val arguments = JSONObject().put("environment", "linux").put("command", command).toString()
    val receipt = output.toByteArray().size.let { bytes ->
        JSONObject().put("synthetic", true).put("ok", true).put("stdout", output).put("environment", "linux")
            .put("backend", "linux:debian").put("uid", 0).put("guest_uid", 0).put("host_root", true)
            .put("execution", "executed").put("state", "exited").put("exit_code", 0).put("offset", 0)
            .put("next_offset", bytes).put("total_bytes", bytes).put("has_more", false).put("output_complete", true).toString()
    }
    fun reasoning(lane: Int, turn: Int) = """
        **第 $lane 路 · 第 $turn 轮：核对长会话的帧记录**

        先把这次切换的起点和第一帧内容对齐。列表出现不代表目标消息已经可见，标题更新也不能代替消息首绘。接下来要分别检查手指离开前的拖动、松手之后的惯性滚动，以及弹窗收起后原会话是否仍停在刚才的位置。

        我会按时间顺序查看采样记录，保留跨过分组边界的长帧。命令区显示脚本开头，输出区显示最后几行，完整记录还要能从详情里读到。如果其中一次文件读取失败，需要把失败和后续重试分开记录，不能用重试成功覆盖第一次结果。

        最后对照片段里的图片、表格和代码块。遇到上下文压缩时，核对上一段的摘要有没有保留待办、已完成的核验和未确认的数据，再继续检查下一段。
    """.trimIndent()

    /** Add history without removing any original table, file, receipt, or image. */
    fun augment(row: Message, lane: Int, turn: Int): Message {
        if (turn != 55 && (turn !in 0..48 || turn % 3 != 0)) return row
        val key = "archive-$lane-$turn"
        val call = ToolInvocation(ToolCallId(key), "terminal_exec", arguments)
        val original = row.historySegments.single()
        val summary = ReportedReasoning("thought-$key", reasoning(lane, turn), 4200L, blockOffset = original.blocks.size)
        val blocks = original.blocks + MessageBlock.Tool(call, receipt) + MessageBlock.Text("result-$key", "\n\n第 $turn 组离线记录已核对，保留全部帧样本。")
        val protocol = original.protocolItems + listOf(JSONObject().put("type", "function_call").put("call_id", key)
            .put("name", call.name).put("arguments", arguments).toString(), JSONObject().put("type", "function_call_output")
            .put("call_id", key).put("output", receipt).toString())
        return row.copy(blocks = blocks, protocolItems = protocol, historySegments = listOf(original.copy(
            blocks = blocks, protocolItems = protocol, reportedReasoning = original.reportedReasoning + summary)))
    }
}
