package app.daiyu.android.ui.screens.chat.conversation

internal fun isMcpToolName(name: String): Boolean =
    name.matches(Regex("mcp_(?:[0-7]|live_[0-9]+_[0-9]+)_call"))

/** Keep the timeline title and icon together, keyed by the protocol operation. */
internal data class ScreenOperationLabel(val title: String, val glyph: String)

private val screenReads = mapOf(
    "observe" to ScreenOperationLabel("查看屏幕", "screen"),
    "screenshot" to ScreenOperationLabel("手机截图", "screenShot"),
    "status" to ScreenOperationLabel("查看屏幕占用状态", "screen"),
)
private val screenActions = mapOf(
    "tap" to ScreenOperationLabel("点击", "tap"),
    "coordinate_tap" to ScreenOperationLabel("坐标点击", "tap"),
    "long_press" to ScreenOperationLabel("长按", "longPress"),
    "coordinate_long_press" to ScreenOperationLabel("坐标长按", "longPress"),
    "swipe" to ScreenOperationLabel("滑动屏幕", "swipe"),
    "scroll_forward" to ScreenOperationLabel("向前滚动", "scroll"),
    "scroll_backward" to ScreenOperationLabel("向后滚动", "scroll"),
    "input" to ScreenOperationLabel("输入", "keyboard"),
    "ime_submit" to ScreenOperationLabel("键盘提交", "keyboard"),
    "back" to ScreenOperationLabel("返回", "systemKey"),
    "home" to ScreenOperationLabel("返回桌面", "systemKey"),
    "recents" to ScreenOperationLabel("查看最近任务", "systemKey"),
    "notifications" to ScreenOperationLabel("打开通知栏", "systemKey"),
)

internal fun screenOperationLabel(toolName: String, operation: String?): ScreenOperationLabel? = when (toolName) {
    "screen" -> screenReads[operation]
    "screen_action" -> screenActions[operation]
    else -> null
}

/** Match protocol identifiers, never translated titles or result prose. */
internal fun toolOperationGlyph(toolName: String, arguments: String): String =
    toolOperationGlyph(toolName, ToolPresentationJson(arguments))

internal fun toolOperationGlyph(toolName: String, argumentJson: ToolPresentationJson): String {
    val args by lazy { argumentJson.read(Int.MAX_VALUE) }
    return when (toolName) {
        "assistant_memory_search", "skills_list" -> "search"
        "assistant_memory_read", "assistant_memory_write", "assistant_memory_delete", "skills_read" -> "book"
        "skills_read_resource" -> "resource"
        "run_child_models" -> "batch"
        "start_child_tasks" -> "launchBackground"
        "list_subagents" -> "list"
        "inspect_child_tasks" -> "inspect"
        "get_child_task" -> "receive"
        "control_child_task" -> when (args?.optString("action")) {
            "continue" -> "play"; "pause" -> "pause"; "stop" -> "stop"; else -> "generic"
        }
        "direct_child_task" -> when (args?.optString("kind")) {
            "APPEND" -> "add"; "REPLACE" -> "swap"; "REDISPATCH" -> "retry"; else -> "generic"
        }
        "wait_seconds" -> "timer"
        "terminal_exec", "terminal_pty_step", "shizuku_execute" -> "terminal"
        "terminal_read", "terminal_pty_read" -> "output"
        "terminal_job_start" -> "launchBackground"
        "terminal_job_read" -> "receive"
        "list_files" -> "list"
        "file_metadata" -> "inspect"
        "read_text_file", "read_image", "terminal_workspace_read" -> "file"
        "deliver_files" -> "send"
        "browser_read", "browser_write" -> when (args?.optString("action")) {
            "list_tabs", "new_tab", "close_tab" -> "tabs"
            "get_readable", "get_text" -> "article"
            "find_elements", "get_backbone" -> "element"
            "get_page_info", "navigate" -> "webpage"
            "screenshot" -> "webCamera"
            "click", "hover" -> "cursor"
            "type" -> "webInput"
            "scroll", "scroll_and_collect" -> "webScroll"
            "execute_js" -> "code"
            "fetch" -> "download"
            "get_cookies", "set_cookies" -> "cookie"
            "set_user_agent", "set_viewport" -> "settings"
            "wait_for_selector", "wait_for_dom_stable" -> "waitPage"
            "reload" -> "refresh"; "go_back" -> "history"; "go_forward" -> "send"
            else -> "generic"
        }
        "screen", "screen_action" -> screenOperationLabel(toolName, args?.optString("operation"))?.glyph ?: "generic"
        "launch_app" -> "appOpen"
        "r08_virtual_display_step" -> "device"
        "r08_virtual_display_read" -> "screen"
        "search_apps" -> "appSearch"
        "get_battery_status" -> "battery"
        "device_status" -> "chip"
        "network_status", "platform_set_wifi" -> "wifi"
        "device_time" -> "clock"
        "device_audio", "platform_set_volume" -> "volume"
        "device_environment" -> "device"
        "platform_permissions" -> "lock"
        "last_known_location" -> "pin"
        "search_media" -> if (args?.optString("kind") == "audio") "music" else "album"
        "calendar_events" -> "calendar"
        "search_contacts" -> "contacts"
        "app_notifications", "current_notifications" -> "bell"
        "notification_history", "context_archive_page", "read_compacted_history", "message_reference_read", "conversation_reference_read" -> "history"
        "platform_set_alarm" -> "alarm"
        "platform_set_timer" -> "timer"
        "platform_media_key" -> "media"
        "control_generation_task" -> when (args?.optString("action")) {
            "stop" -> "stop"
            "inspect" -> "generationProgress"
            else -> "controls"
        }
        "generate_images" -> "create"
        "generate_videos" -> "videoCreate"
        "context_usage" -> "contextRead"
        "ask_user" -> "question"
        else -> if (isMcpToolName(toolName)) "toolCall" else "generic"
    }
}
