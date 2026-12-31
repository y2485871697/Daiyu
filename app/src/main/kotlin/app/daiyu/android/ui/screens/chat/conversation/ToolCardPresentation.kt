package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.integration.tools.WaitSecondsTool
import app.daiyu.android.terminal.TerminalJobCompletionEvidence
import app.daiyu.android.terminal.TerminalJobHistoryReader
import org.json.JSONObject

/** 按工具名和操作类型生成卡片分类、标题及摘要。 */
internal object ToolCardPresentations {
    val categories = setOf("memory", "skills", "delegation", "child_control", "workspace", "terminal", "background_job", "files", "image_read", "browser", "gui", "apps", "device_read", "personal_search", "system_action", "generation", "speech", "mcp", "context", "user_question", "generic")
    data class Presentation(val category: String, val title: String, val summary: String, val sections: List<ToolDetailSectionUi>, val details: ToolCategoryDetailsUi, val targetLabel: String? = null, val hasScreenScreenshot: Boolean = false, val hasBrowserScreenshot: Boolean = false, val operationGlyph: String = "generic", val terminalWaiting: Boolean = false, val terminalReadSucceeded: Boolean = false,
        val terminalJob: TerminalJobHistoryReader.Record? = null, val waitElapsedMillis: Long? = null, val waitTargetMillis: Long? = null)
    private val tools = buildMap {
        fun group(category: String, vararg entries: Pair<String, String>) { entries.forEach { (name, title) -> put(name, category to title) } }
        group("memory", "assistant_memory_search" to "检索记忆", "assistant_memory_read" to "读取记忆", "assistant_memory_write" to "写入记忆",
            "assistant_memory_delete" to "删除记忆")
        group("skills", "skills_list" to "查找技能", "skills_read" to "读取技能说明", "skills_read_resource" to "读取技能资源")
        group("delegation", "run_child_models" to "批量委派", "start_child_tasks" to "后台委派")
        group("child_control", "direct_child_task" to "指导子任务", "list_subagents" to "查看可用子代理", "inspect_child_tasks" to "查看子任务状态",
            "get_child_task" to "读取子任务结果", "control_child_task" to "控制子任务")
        group("terminal", "terminal_exec" to "执行命令", "terminal_read" to "读取命令输出", "terminal_workspace_read" to "读取工作区文本", "terminal_pty_step" to "执行终端步骤", "terminal_pty_read" to "读取输出", "shizuku_execute" to "执行命令")
        group("background_job", "terminal_job_start" to "启动后台任务", "terminal_job_read" to "读取后台结果")
        group("files", "deliver_files" to "交付文件", "list_files" to "列目录", "file_metadata" to "读取文件信息", "read_text_file" to "读取文件")
        group("image_read", "read_image" to "读取图片")
        group("browser", "browser_read" to "读取网页", "browser_write" to "操作网页")
        group("gui", "launch_app" to "提交应用启动", "screen" to "查看屏幕", "screen_action" to "操作屏幕", "r08_virtual_display_step" to "执行虚拟显示步骤", "r08_virtual_display_read" to "读取虚拟显示状态")
        group("apps", "search_apps" to "查找应用")
        group("device_read", "get_battery_status" to "查询电池", "device_status" to "查询设备状态", "network_status" to "查询网络", "device_time" to "查询时间", "device_audio" to "查询音频环境", "device_environment" to "查询设备环境", "platform_permissions" to "查询应用权限", "last_known_location" to "查询位置")
        group("personal_search", "search_media" to "检索媒体元数据", "calendar_events" to "检索日历", "search_contacts" to "检索联系人", "app_notifications" to "读取本应用通知", "current_notifications" to "检索通知", "notification_history" to "检索通知历史")
        group("system_action", "platform_set_alarm" to "设置闹钟", "platform_set_timer" to "设置计时器", "platform_set_volume" to "调整音量", "platform_media_key" to "控制媒体", "platform_set_wifi" to "切换 Wi-Fi")
        group("generation", "get_generation_options" to "查询生成参数", "generate_images" to "生成图片", "generate_videos" to "生成视频", "control_generation_task" to "管理生成任务")
        group("context", "message_reference_read" to "读取消息引用", "conversation_reference_read" to "读取会话引用", "context_archive_page" to "读取历史档案", "read_compacted_history" to "读取历史原文", "context_usage" to "查询上下文")
        group("user_question", "ask_user" to "向用户提问")
        group("system_action", WaitSecondsTool.NAME to "等待")
    }
    private fun Any.strictWholeLong(): Long? = when (this) {
        is Int -> toLong()
        is Long -> this
        else -> null
    }

    internal fun terminalCategory(name: String): String? =
        tools[name]?.first?.takeIf { it == "terminal" || it == "background_job" }

    private val browserActions = mapOf("list_tabs" to "查看标签页", "get_readable" to "读取正文", "get_text" to "读取正文", "find_elements" to "查找元素", "get_page_info" to "读取页面信息", "get_backbone" to "读取页面结构", "screenshot" to "网页截图", "new_tab" to "新建标签页", "close_tab" to "关闭标签页", "navigate" to "打开页面", "click" to "网页点击", "type" to "网页输入", "hover" to "悬停网页元素", "scroll" to "网页滚动", "execute_js" to "执行网页脚本", "fetch" to "获取网页资源", "get_cookies" to "读取 Cookie", "set_cookies" to "设置 Cookie", "scroll_and_collect" to "滚动收集网页内容", "set_user_agent" to "设置浏览器标识", "set_viewport" to "设置网页视口", "wait_for_selector" to "等待网页元素", "wait_for_dom_stable" to "等待页面稳定", "reload" to "刷新网页", "go_back" to "网页后退", "go_forward" to "网页前进")

    fun present(toolName: String, arguments: String, result: String?): Presentation =
        presentParsed(toolName, arguments, result, ToolPresentationJson(arguments), ToolPresentationJson(result))

    /** Chat does not display the technical documents; do not build or cache their JSON copies. */
    internal fun presentForChat(toolName: String, arguments: String, result: String?): Presentation {
        fun card() = presentParsed(toolName, arguments, result, ToolPresentationJson(arguments),
            ToolPresentationJson(result), includeTechnical = false)
        val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
        return if (probe == null) card() else probe.during(
            app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.CHAT_DETAILS) {
                probe.cardInput(toolName.length.toLong() + arguments.length + (result?.length ?: 0))
                card()
            }
    }

    internal fun presentArchiveHeader(toolName: String, arguments: String, result: String?): Presentation =
        presentParsed(toolName, arguments, result, ToolPresentationJson(arguments), ToolPresentationJson(result),
            includeTechnical = false, includeDetails = false)

    internal fun presentParsed(toolName: String, arguments: String, result: String?,
        argumentJson: ToolPresentationJson, resultJson: ToolPresentationJson,
        includeTechnical: Boolean = true, includeDetails: Boolean = true): Presentation {
        val args = argumentJson.read(65_536)
        val screenScreenshot = toolName == "screen" && (args?.optString("operation") == "screenshot" ||
            (args?.optString("operation") == "observe" && !args.has("observation_id") &&
                app.daiyu.android.media.NativeScreenImage.isVisualFallback(result)))
        var kind = tools[toolName] ?: if (isMcpToolName(toolName)) "mcp" to "调用 MCP 工具" else "generic" to "执行其他工具"
        val branch = when (toolName) {
            "assistant_memory_delete" -> if (args?.has("replacement") == true) "更新记忆" else null
            "browser_read", "browser_write" -> browserActions[args?.optString("action")]
            "screen", "screen_action" -> screenOperationLabel(toolName, args?.optString("operation"))?.title
            "control_generation_task" -> when (args?.optString("action")) {
                "inspect" -> "查看生成任务"
                "stop" -> "停止生成任务"
                else -> null
            }
            "search_media" -> if (args?.optString("kind") == "audio") "检索音乐" else "检索相册"
            "control_child_task" -> mapOf("continue" to "继续子任务", "pause" to "暂停子任务", "stop" to "停止子任务")[args?.optString("action")]
            "direct_child_task" -> mapOf("APPEND" to "追加子任务", "REPLACE" to "替换子任务", "REDISPATCH" to "失败后重新委派")[args?.optString("kind")]
            else -> null
        }
        if (branch != null) kind = kind.first to branch
        else if (toolName in setOf("browser_read", "browser_write", "screen", "screen_action", "direct_child_task", "control_child_task", "control_generation_task")) {
            // Unknown operations keep the registered tool title but not specialized detail parsing.
            kind = "generic" to kind.second
        }
        // Free-form strings (commands, URLs, paths, errors, prompts, opaque MCP data) are not echoed.
        val paramKeys = when (kind.first) {
            "browser" -> listOf("tab_id", "max_chars", "offset", "amount")
            "files", "skills", "memory" -> listOf("max_bytes", "offset", "limit")
            "personal_search", "apps" -> listOf("limit", "max_age_hours")
            "system_action" -> listOf("hour", "minute", "seconds", "index", "duration_seconds", "percent")
            else -> emptyList()
        }
        val params = numbers(args, paramKeys)
        val output = resultJson.read(65_536)
        val terminalResult = if (toolName == "terminal_exec" || toolName == "terminal_read") resultJson.read(2_097_152) else null
        val wait = terminalResult?.let {
            if (it.opt("outcome") == "PENDING" && it.opt("execution") == "in_progress" &&
                it.opt("snapshot_only") == true && it.opt("completed") == false && it.opt("replay_allowed") == false)
                when (it.opt("wait_state")) {
                    "running" -> "取样时仍在运行"
                    "finalizing_output" -> "进程已退出，输出仍在收尾"
                    else -> null
                }
            else null
        }
        val readSucceeded = toolName == "terminal_read" && terminalResult != null && terminalResult.opt("ok") == true &&
            (wait != null || terminalResult.opt("execution") == "executed" && terminalResult.opt("state") == "exited")
        val returned = when (toolName) {
            "launch_app" -> if (output?.optString("status") == "PLATFORM_LAUNCH_ACCEPTED_NOT_VERIFIED")
                listOf("启动请求已受理 · 界面未核实") else emptyList()
            "platform_permissions" -> if (output?.optJSONObject("data")?.optString("scope") == "current_app_selected_permissions_only")
                listOf("仅本应用普通权限 · 不含无障碍诊断") else emptyList()
            "terminal_exec", "terminal_read" -> listOf(numbers(output, listOf("exit_code", "offset", "next_offset", "total_bytes")),
                flags(output, listOf("has_more", "log_truncated", "output_complete", "log_available")),
                choice(output, "state", terminalStates), choice(output, "reason", terminalUnknownReasons),
                choice(output, "unknown_reason", terminalUnknownReasons)).distinct()
            "terminal_pty_step" -> listOf(flags(output, listOf("pty", "persistent_shell", "opened")),
                choice(output, "command_completion", mapOf("unknown" to "命令完成未确认")))
            "terminal_pty_read" -> listOf(numbers(output, listOf("offset", "next_offset", "total_bytes", "wait_status")),
                flags(output, listOf("has_more", "log_truncated", "leader_exited", "scope_drain_confirmed")),
                choice(output, "state", terminalStates))
            "terminal_job_read" -> listOf(numbers(output, listOf("exit_code", "offset", "next_offset", "total_bytes")),
                flags(output, listOf("has_more", "log_truncated", "output_complete", "log_available")),
                choice(output, "state", terminalStates), choice(output, "mode", mapOf("async" to "异步任务", "daemon" to "守护任务")))
            "run_child_models" -> listOf(arrayCount(output, "results", "返回任务数"))
            "start_child_tasks" -> listOf(arrayCount(output, "tasks", "入队任务数"), flags(output, listOf("accepted", "completed")))
            "list_subagents" -> listOf(arrayCount(output, "available_profiles", "可用子代理数"))
            "inspect_child_tasks" -> listOf(numbers(output, listOf("total_count")))
            "get_child_task", "control_child_task" -> listOf(flags(output, listOf("new_request", "settled")))
            "direct_child_task" -> listOf(flags(output, listOf("new_request")))
            "screen" -> listOf(arrayCount(output, "nodes", "节点数"), numbers(output, listOf("width", "height", "expires_after_ms")), flags(output, listOf("truncated")))
            "screen_action" -> listOf(flags(output, listOf("verified_ui_result")))
            "r08_virtual_display_step", "r08_virtual_display_read" -> listOf(numbers(output, listOf("width", "height", "frameCount", "bytes")),
                flags(output, listOf("ownerTransportReady", "displayInitialized", "hasFrame", "sourceEmpty")))
            else -> listOf(numbers(output, when (kind.first) {
                "files", "skills" -> listOf("bytes", "size", "count", "total", "offset")
                "personal_search", "apps", "memory" -> listOf("count", "total")
                "generation" -> listOf("count", "width", "height", "duration_ms")
                else -> emptyList()
            }))
        }.filter { it.isNotBlank() }.joinToString(" · ")
        val closedTabId = if (toolName == "browser_write" && args?.opt("action") == "close_tab" &&
            output?.optJSONObject("browser_control") != null && output.opt("ok") != false && !output.has("error")) {
            (output.opt("text") as? String)?.takeIf { it.length <= 128 }?.let { text ->
                ToolPresentationJson(text).read(128)?.opt("closedTabId")?.strictWholeLong()?.takeIf { it in 0L..2L }
            }
        } else null
        val summary = when {
            closedTabId != null -> "已关闭标签页 · Tab $closedTabId"
            toolName in setOf("launch_app", "platform_permissions") && returned.isNotBlank() -> returned
            kind.first in setOf("delegation", "child_control") -> ""
            kind.first == "personal_search" -> "仅显示检索范围与数量，私密正文已隐藏"
            readSucceeded && wait != null -> "原命令：$wait"
            params.isNotBlank() -> params
            wait != null -> wait
            result == null -> "等待执行回执"
            else -> "已收到返回内容，状态以执行回执为准"
        }
        val target = if (kind.first in setOf("terminal", "background_job")) TerminalToolTarget.fromPresentation(toolName, resultJson) else null
        val details = if (!includeDetails) ToolCategoryDetailsUi("", notice = "") else ToolCategoryDetails.project(kind.first, arguments, result, toolName, target, screenScreenshot, argumentJson, resultJson, includeTechnical = includeTechnical)
        val sections = if (!includeDetails) emptyList() else buildList {
            if (kind.first in setOf("delegation", "child_control")) {
                details.rich.prose?.let { add(ToolDetailSectionUi("结果", it.text)) }
                return@buildList
            }
            if (arguments.isNotBlank()) add(ToolDetailSectionUi("参数摘要", params.ifBlank { "自由文本、标识与敏感字段不在卡片中展开" }))
            add(ToolDetailSectionUi(if (kind.first in setOf("terminal", "background_job")) "输出摘要" else "结果摘要", returned.ifBlank { if (result == null) "尚无返回内容" else "已保存返回内容；原始正文不在卡片中展开" }))
            if (readSucceeded && wait != null) add(ToolDetailSectionUi("原命令（读取时）", wait))
            if (kind.first == "gui") add(ToolDetailSectionUi("操作回执", "工具调用记录，实际结果请查看当前界面"))
        }
        val waitSeconds = if (toolName == WaitSecondsTool.NAME)
            args?.opt("seconds")?.strictWholeLong()?.takeIf { it in 1..WaitSecondsTool.MAX_SECONDS } else null
        val operationTitle = if (toolName == WaitSecondsTool.NAME) {
            waitSeconds?.let { "等待 $it 秒" } ?: "等待"
        } else if (kind.first == "generic" && toolName !in tools && toolName.matches(Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}"))) {
            "执行其他工具 · $toolName"
        } else kind.second
        val title = target?.let { "$operationTitle · ${it.label}" } ?: operationTitle
        return Presentation(kind.first, title, summary, sections, details, target?.label, screenScreenshot,
            hasBrowserScreenshot = toolName in setOf("browser_read", "browser_write") && argumentJson.read(Int.MAX_VALUE)?.optString("action") == "screenshot",
            operationGlyph = toolOperationGlyph(toolName, argumentJson), terminalWaiting = toolName == "terminal_exec" && wait != null,
            terminalReadSucceeded = readSucceeded,
            waitTargetMillis = waitSeconds?.times(1_000L),
            waitElapsedMillis = if (toolName == WaitSecondsTool.NAME &&
                (output?.opt("ok") == true || output?.opt("error") == "wait_cancelled"))
                output?.opt("elapsed_ms")?.strictWholeLong()?.takeIf { it >= 0 } else null,
            terminalJob = terminalResult?.let { value ->
                when {
                    toolName == "terminal_exec" && wait != null -> terminalCardJob(value)
                    readSucceeded && wait == null -> terminalCardJob(value)?.takeIf { job ->
                        argumentJson.read(65_536)?.opt("job_id") == job.jobId
                    }?.let { job ->
                        val exit = TerminalJobCompletionEvidence.observed(value, job)
                        job.copy(exitCode = exit).takeIf { exit != null }
                    }
                    else -> null
                }
            })
    }

    private fun terminalCardJob(value: JSONObject): TerminalJobHistoryReader.Record? {
        val job = (value.opt("job_id") as? String)?.takeIf { it.matches(terminalJobId) } ?: return null
        val owner = (value.opt("owner") as? String)?.takeIf(String::isNotBlank) ?: return null
        val scope = (value.opt("scope") as? String)?.takeIf(String::isNotBlank) ?: return null
        val session = (value.opt("session_id") as? String)?.takeIf(String::isNotBlank) ?: return null
        val backend = (value.opt("backend") as? String)?.takeIf { it in setOf("android", "linux:debian", "linux:alpine") } ?: return null
        if (value.opt("mode") != "sync") return null
        if (value.opt("root") !is Boolean) return null
        return TerminalJobHistoryReader.Record(job, owner, scope, session, "sync", backend,
            scopeDrainRequired = TerminalJobCompletionEvidence.scopeDrainRequired(value, backend))
    }

    private val terminalJobId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private fun arrayCount(value: JSONObject?, key: String, label: String): String =
        value?.optJSONArray(key)?.let { "$label：${it.length()}" }.orEmpty()

    private fun flags(value: JSONObject?, keys: List<String>): String = keys.mapNotNull { key ->
        val flag = value?.opt(key) as? Boolean ?: return@mapNotNull null
        "${labels.getValue(key)}：${if (flag) "是" else "否"}"
    }.joinToString(" · ")

    private fun choice(value: JSONObject?, key: String, options: Map<String, String>): String =
        options[value?.opt(key) as? String].orEmpty()

    private val terminalUnknownReasons = mapOf(
        "pty_startup_unknown_not_replayed" to "启动未确认", "transport_receipt_lost" to "命令回执未收到",
        "command_delivery_unknown_not_replayed" to "命令派发未确认", "status_read_failed" to "读取任务状态失败",
        "status_receipt_invalid" to "状态回执校验失败", "operation_journal_unavailable" to "终端日志不可用",
        "journal_commit_unknown_not_replayed" to "终端日志提交未确认", "job_metadata_commit_unknown_not_replayed" to "任务记录提交未确认",
        "receipt_persistence_failed" to "操作回执未能保存", "wait_interrupted" to "等待被中断",
        "output_read_failed" to "输出读取失败", "process_wait_failed" to "等待进程失败",
        "scope_drain_unconfirmed" to "进程组收尾未确认", "running_identity_unconfirmed" to "运行中进程身份未确认",
        "output_finalization_unconfirmed" to "输出收尾未确认", "exit_receipt_missing" to "缺少有效退出回执",
        "historical_exit_receipt_missing" to "历史记录缺少有效退出回执", "cancelled_while_waiting" to "等待时任务被取消",
        "session_closed_during_dispatch_unknown" to "派发时会话已关闭", "timeout_outcome_unknown_not_replayed" to "超时后仍无法核实",
        "completion_unconfirmed" to "缺少可验证的完成证据", "outcome_unknown_not_replayed" to "终端日志中的执行结果未确认",
        "legacy_equivalence_unknown_not_replayed" to "旧日志中的等价操作结果未确认",
        "equivalent_outcome_unknown_not_replayed" to "等价操作的结果未确认")

    private val terminalStates = mapOf("starting" to "启动中", "running" to "进程运行中", "closed" to "会话已关闭",
        "exited" to "进程已退出", "unknown" to "进程状态未确认", "pending" to "排队中", "dispatching" to "派发中",
        "dispatched" to "已派发", "start_failed" to "启动失败", "cancelled_before_dispatch" to "派发前取消",
        "unknown_after_process_restart" to "进程重启后状态未确认")

    private fun numbers(value: JSONObject?, keys: List<String>): String = keys.mapNotNull { key ->
        val number = value?.opt(key) as? Number ?: return@mapNotNull null
        val long = number.toLong()
        if (number.toString() != long.toString() || long !in -1_000_000_000L..1_000_000_000L) return@mapNotNull null
        "${labels[key] ?: key}：$long"
    }.joinToString(" · ")
    private val labels = mapOf("total_bytes" to "总字节数", "wait_status" to "原始等待状态", "frameCount" to "帧数", "expires_after_ms" to "观察有效毫秒",
        "pty" to "伪终端", "persistent_shell" to "持久会话", "opened" to "会话已打开", "has_more" to "还有输出", "log_truncated" to "日志已截断",
        "leader_exited" to "主进程已退出", "scope_drain_confirmed" to "进程组排空已确认", "output_complete" to "输出已读完", "log_available" to "日志可读取",
        "accepted" to "已接纳", "completed" to "子任务已完成", "current_configuration_available" to "当前委派配置可用", "settled" to "子任务已结束", "new_request" to "新请求", "truncated" to "节点已截断", "verified_ui_result" to "界面结果已核实",
        "ownerTransportReady" to "宿主通道就绪", "displayInitialized" to "显示已初始化", "hasFrame" to "已有画面", "sourceEmpty" to "画面源为空","tab_id" to "标签", "max_chars" to "字符上限", "max_bytes" to "字节上限", "offset" to "偏移", "amount" to "滚动量", "limit" to "数量上限", "max_age_hours" to "回溯小时", "hour" to "小时", "minute" to "分钟", "seconds" to "计时秒数", "index" to "音量档位", "duration_seconds" to "计时秒数", "percent" to "百分比", "exit_code" to "退出码", "bytes" to "字节数", "next_offset" to "下次偏移", "size" to "大小", "count" to "数量", "total" to "总数", "width" to "宽度", "height" to "高度", "duration_ms" to "时长毫秒")
}
