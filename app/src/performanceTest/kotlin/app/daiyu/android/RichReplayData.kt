package app.daiyu.android

import app.daiyu.android.delivery.DeliveryFiles
import app.daiyu.android.delivery.DeliveryRequest
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Deterministic, offline records. No shell, provider, network, or production workspace. */
internal object RichReplayData {
    private fun table(key: String, rows: Int) = buildString {
        append("|会话|阶段 Stage|样本数|首绘 ms|耗时 P95|内存 MiB|校验结果|备注说明|\n")
        append("|---|---|---:|---:|---:|---:|---|---|\n")
        repeat(rows) { j ->
            append("|$key|第${j + 1}轮|${67+j}|${215 + j*3}|${31+j}.6|${154+j*2}|一致|多窗口并行读写与滚动验证|\n")
        }
    }
    private fun code(k: Int) = when (k % 4) {
        0 -> "```kotlin\n// 按批次统计帧时间\nval elapsed = frames.map { it.end - it.start }\nprintln(elapsed.sorted())\n```"
        1 -> "```sql\nSELECT phase, count(*) AS samples, max(duration_ms)\nFROM frame_samples GROUP BY phase ORDER BY phase;\n```"
        2 -> "```python\n# 忽略缺失值，保留零耗时\nvalues = [n for n in source if n is not None]\nprint(sorted(values)[-5:])\n```"
        else -> "```json\n{\"场景\":\"切换会话\",\"samples\":[13,17,23],\"标签\":[\"中文\",\"English\"]}\n```"
    }
    private fun prose(key: String) = "### 第 $key 组：并发会话与长消息\n\n**先核对实际位移**，再比较不同页面的首绘。中文换行与 English 标识符 `frameTimeNanos` 混排，不把加载完成误当成屏幕已经呈现。\n\n> 重点检查松手以后是否继续平滑移动，以及回弹时有没有跳帧。\n\n"
    fun stream(lane: Int): List<String> = buildString {
        repeat(4) { i -> append(prose("$lane-$i")); append(table("$lane-$i", 12)); append('\n'); append(code(i)); append("\n\n") }
    }.chunked(24)

    fun files(dir: File, lane: Int): Pair<String, String> {
        val root = File(dir, "rich-$lane"); check(root.mkdir())
        val bodies = listOf("压测报告.md" to (prose("$lane") + table("$lane", 64)),
            "帧明细.csv" to ("序号,时间,阶段\n" + (1..512).joinToString("\n") { "$it,${it*8},滑动" }),
            "分析脚本.py" to "# 离线样例\nprint('检查帧时间')\n",
            "对照页面.html" to "<!doctype html><meta charset=utf-8><title>对照</title><pre>${table("$lane", 24)}</pre>")
        val req = bodies.map { (name, content) ->
            File(root, name).writeText(content)
            DeliveryRequest(name, "第 $lane 组，离线合成数据")
        }
        val store = DeliveryFiles(dir, root)
        val result = store.register(req) { false }
        val decoded = DeliveryFiles.decode(result)
        check(decoded.size == bodies.size && decoded.all { store.checkSize(it) })
        val args = JSONObject().put("files", JSONArray().apply { req.forEach {
            put(JSONObject().put("path", it.path).put("description", it.description))
        } }).toString()
        return args to result
    }

    fun answer(base: Message, lane: Int, i: Int, files: Pair<String, String>, expanded: Boolean = false,
        extraRows: Int = 0): Message {
        val key = "$lane-$i"
        val blocks = mutableListOf<MessageBlock>()
        val protocol = mutableListOf<String>()
        fun tool(name: String, arguments: String, result: String) {
            val id = "fixture-$key-${blocks.size}"
            blocks.add(MessageBlock.Tool(ToolInvocation(ToolCallId(id), name, arguments), result))
            protocol += JSONObject().put("type", "function_call").put("call_id", id).put("name", name).put("arguments", arguments).toString()
            protocol += JSONObject().put("type", "function_call_output").put("call_id", id).put("output", result).toString()
        }
        blocks.add(MessageBlock.Text("lead-$key", prose(key) + table(key, if (i == 55) 36 else 8) + "\n" + code(i)))
        if (i == 55 || i % 6 == 0) {
            val commands = listOf("pwd", "wc -l 帧明细.csv", "head -n 40 帧明细.csv", "cat 压测报告.md")
            commands.take(if (i == 55) 4 else 2).forEachIndexed { j, command ->
                val stdout = when (j) {
                    0 -> "/workspace\n"
                    1 -> "513 帧明细.csv\n"
                    2 -> "序号,时间,阶段\n" + (1..39).joinToString("\n") { "$it,${it*8},滑动" }
                    else -> prose("$lane") + table("$lane", 64)
                }
                val length = stdout.toByteArray().size
                tool("terminal_exec", JSONObject().put("environment", "linux").put("command", command).toString(),
                    JSONObject().put("ok", true).put("stdout", stdout).put("environment", "linux").put("state", "exited")
                        .put("execution", "executed").put("exit_code", 0).put("offset", 0).put("next_offset", length)
                        .put("total_bytes", length).put("has_more", false).put("output_complete", true).apply {
                            if (expanded) put("backend", "linux:debian").put("guest_uid", 0).put("uid", 0).put("synthetic", true)
                        }.toString())
            }
            tool("device_status", "{}", """{"ok":true,"battery":86,"android_version":"14","synthetic":true}""")
            tool("network_status", "{}", """{"ok":true,"validated":true,"transports":["WIFI"]}""")
            if (i == 55) {
                tool("read_text_file", "{}", JSONObject().put("ok", true).put("text", table(key, 24)).toString())
                tool("deliver_files", files.first, files.second)
            }
            blocks.add(MessageBlock.Text("tail-$key", "\n\n**核对结果**：本组记录已整理，以下是处理步骤。\n\n" + code(i+1) + "\n\n" + table(key, 6)))
        }
        if (i == 55 && extraRows > 0) {
            check(expanded)
            blocks.add(MessageBlock.Text("extended-$key", "\n\n" + prose(key) + table(key, extraRows)))
        }
        return base.copy(blocks = blocks, protocolItems = protocol,
            historySegments = listOf(MessageHistorySegment(base.id, base.role, blocks, protocol)))
    }
}
