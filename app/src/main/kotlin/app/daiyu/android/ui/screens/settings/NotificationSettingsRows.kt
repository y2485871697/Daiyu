package app.daiyu.android.ui.screens.settings

import android.content.Context
import androidx.compose.runtime.*
import app.daiyu.android.platform.CrossAppNotifications
import app.daiyu.android.platform.PlatformReadTool

/** Explicit local capture consent is independent of the two outbound/run consents. */
@Composable
internal fun NotificationSettingsRows(context: Context, tool: PlatformReadTool, revision: Int,
    act: (() -> Unit) -> Unit, onPermission: (PlatformReadTool, String) -> Unit) {
    val host = remember(context) { CrossAppNotifications.from(context) }
    var recording by remember(revision) { mutableStateOf(host.recording()) }
    SettingsRow("打开系统通知读取授权", summary = "通知访问与发送通知是两项权限。授权后请检查监听连接，工具和数据发送需单独开启。",
        onClick = { act { onPermission(tool, "") } })
    if (tool == PlatformReadTool.NOTIFICATION_HISTORY) {
        SettingsSwitchRow("单独启用本地通知历史记录", recording, onCheckedChange = { enabled ->
            act { host.record(enabled); recording = host.recording() }
        })
        SettingsRow("关闭记录并清除通知历史", onClick = { act { host.record(false); recording = false } },
            summary = "立即停采并清除独立通知记录；不回写/删除已发送的聊天消息。")
        SettingsRow("记录范围与预算", summary = "仅记录启用后收到的新通知。最多保留 7 天、500 条、512 KiB，每条最多 4096 字节。断连、系统过滤或容量限制可能导致记录缺失。后台记录不能直接发送给模型。")
    }
}
