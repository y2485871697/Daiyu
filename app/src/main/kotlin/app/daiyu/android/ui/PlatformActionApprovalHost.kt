package app.daiyu.android.ui

import app.daiyu.android.ui.components.materialImeCursorColor
import app.daiyu.android.ui.components.managedInput

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import app.daiyu.android.ui.haptics.material.Button
import app.daiyu.android.ui.haptics.material.TextButton
import app.daiyu.android.ui.haptics.material.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.daiyu.android.ChatController
import app.daiyu.android.ControllerPlatformActionPreparation
import app.daiyu.android.domain.Conversation
import app.daiyu.android.platform.actions.PlatformActionKind
import app.daiyu.android.tasksurface.*
import app.daiyu.android.ui.screens.settings.TaskSurfaceLocationDialog
import org.json.JSONObject

internal val RetainedPlatformActionSubmitAction =
    SemanticsPropertyKey<() -> Unit>("RetainedPlatformActionSubmitAction")

/** Original exact-task form. Submission grants the capability; no second app permission dialog. */
@Composable internal fun PlatformActionApprovalHost(
    controller: ChatController,
    conversation: Conversation?, text: String, owner: ChatController.TextSendOwner, visit: Any,
    enabled: Boolean,
    isCurrent: (ChatController.TextSendOwner, String) -> Boolean,
    onAccepted: (ControllerPlatformActionPreparation, Conversation) -> Unit,
    showEntry: Boolean = true,
) {
    var open by remember(owner, visit) { mutableStateOf(false) }
    var kind by remember(owner, visit) { mutableStateOf<PlatformActionKind?>(null) }
    var first by remember(owner, visit) { mutableStateOf("") }
    var second by remember(owner, visit) { mutableStateOf("") }
    var label by remember(owner, visit) { mutableStateOf("") }
    var stream by remember(owner, visit) { mutableStateOf("music") }
    var media by remember(owner, visit) { mutableStateOf("pause") }
    var wifi by remember(owner, visit) { mutableStateOf(false) }
    var preview by remember(owner, visit) { mutableStateOf<ControllerPlatformActionPreparation?>(null) }
    var error by remember(owner, visit) { mutableStateOf<String?>(null) }
    var sending by remember(owner, visit) { mutableStateOf(false) }
    var locationState by remember(owner, visit) { mutableStateOf<TaskSurfaceDecision?>(null) }
    var locationQuestion by remember(owner, visit) { mutableStateOf<TaskSurfaceRunDecision.LocationQuestion?>(null) }
    val active = remember(owner, visit) { java.util.concurrent.atomic.AtomicBoolean(true) }
    val currentState by rememberUpdatedState(isCurrent)
    fun current(expected: ChatController.TextSendOwner, value: String) = active.get() && currentState(expected, value)
    val accepted by rememberUpdatedState(onAccepted)
    fun submit(frozen: ControllerPlatformActionPreparation) {
        if (preview !== frozen || sending || frozen.submitted) return
        if (!current(owner, text)) {
            controller.rejectPlatformAction(frozen); preview = null
            error = "草稿或页面已变化，未发送"
            return
        }
        sending = true
        val queued = runCatching {
            controller.confirmPlatformAction(frozen) { saved ->
                if (saved != null && current(owner, text) && saved.id == frozen.conversationId) {
                    preview = null // RunResources now owns the original scope and its drain.
                    sending = false; open = false
                    accepted(frozen, saved)
                } else {
                    controller.rejectPlatformAction(frozen); preview = null; sending = false
                    error = "发送未受理或编辑内容已变化，请检查草稿"
                }
            }
        }.getOrDefault(false)
        if (!queued) {
            controller.rejectPlatformAction(frozen); preview = null; sending = false
            error = "操作已失效或系统功能不可用"
        }
    }
    DisposableEffect(controller, owner, visit) {
        onDispose { active.set(false); preview?.let(controller::rejectPlatformAction) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showEntry) TextButton(enabled = enabled && preview == null, onClick = { open = !open },
            modifier = Modifier.testTag("platform-action-entry")) {
            Text("系统操作：闹钟 / 计时器 / 音量 / 媒体 / 联网")
        }
        if (open) {
            Text("仅授权应用以普通身份执行本次操作。停止任务后，已提交的操作仍可能生效。闹钟和计时器需在前台提交，系统可能打开时钟界面。")
            PlatformActionKind.entries.forEach { option ->
                TextButton(enabled = enabled && preview == null, onClick = {
                    kind = option; first = ""; second = ""; error = null
                }, modifier = Modifier.testTag("platform-action-${option.name.lowercase()}")) {
                    Text(if (kind == option) "已选择：${option.title}" else option.title)
                }
            }
            val selected = kind
            val editable = enabled && preview == null
            when (selected) {
                PlatformActionKind.ALARM -> {
                    OutlinedTextField(first, { first = it }, enabled = editable, label = { Text("小时 0–23（本地时间）") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                    OutlinedTextField(second, { second = it }, enabled = editable, label = { Text("分钟 0–59") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                    OutlinedTextField(label, { label = it }, enabled = editable, label = { Text("闹钟标签") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                    Text("由默认时钟设置下一次该时间的单次闹钟，请在时钟里确认。")
                }
                PlatformActionKind.TIMER -> {
                    OutlinedTextField(first, { first = it }, enabled = editable, label = { Text("计时秒数 1–86400") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                    OutlinedTextField(label, { label = it }, enabled = editable, label = { Text("计时器标签") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                }
                PlatformActionKind.VOLUME -> {
                    Row { listOf("music" to "媒体", "alarm" to "闹钟").forEach { (value, title) ->
                        TextButton(enabled = editable, onClick = { stream = value }) { Text(if (stream == value) "已选$title" else title) }
                    } }
                    OutlinedTextField(first, { first = it }, enabled = editable, label = { Text("绝对音量级数（非百分比；须在设备实际范围内）") },
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                        modifier = Modifier.managedInput(),
                    )
                    Text("以系统读回的音量为准。勿扰和铃声策略保持不变。")
                }
                PlatformActionKind.MEDIA -> {
                    listOf("play" to "播放", "pause" to "暂停", "stop" to "停止", "next" to "下一首", "previous" to "上一首").forEach { (value, title) ->
                        TextButton(enabled = editable, onClick = { media = value }) { Text(if (media == value) "已选$title" else title) }
                    }
                    Text("发送给系统当前媒体会话，非指定应用；按键提交结果一律 UNKNOWN，不声称已播放或暂停。")
                }
                PlatformActionKind.WIFI -> {
                    if (Build.VERSION.SDK_INT >= 29) Text("当前应用在 Android 10 及以上版本无法切换 Wi-Fi，也不支持切换移动数据、飞行模式和蓝牙。")
                    else Row { Switch(checked = wifi, onCheckedChange = { wifi = it }, enabled = editable); Text(if (wifi) "开启 Wi-Fi" else "关闭 Wi-Fi") }
                }
                null -> Unit
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("platform-action-preview-error")) }
            val originalSubmit: () -> Unit = submitOriginal@{
                    if (!current(owner, text)) { error = "原会话或草稿已变化，未准备"; return@submitOriginal }
                    val arguments = runCatching {
                        val json = JSONObject()
                        when (checkNotNull(selected)) {
                            PlatformActionKind.ALARM -> json.put("hour", first.toLong()).put("minute", second.toLong()).put("label", label)
                            PlatformActionKind.TIMER -> json.put("seconds", first.toLong()).put("label", label)
                            PlatformActionKind.VOLUME -> json.put("stream", stream).put("index", first.toLong())
                            PlatformActionKind.MEDIA -> json.put("key", media)
                            PlatformActionKind.WIFI -> json.put("enabled", wifi)
                        }.toString()
                    }.getOrNull()
                    sending = false
                    preview = arguments?.let { controller.preparePlatformAction(conversation, text, checkNotNull(selected), it) }
                    error = if (preview == null) "当前无法执行，请检查参数、系统支持和任务状态。" else null
                    locationState = null; locationQuestion = null
                    preview?.let { frozen ->
                        if (!frozen.requiresLocation) submit(frozen)
                        else if (!controller.preparePlatformActionLocation(frozen) { route ->
                            if (preview !== frozen || !current(owner, text)) controller.rejectPlatformAction(frozen)
                            else {
                                locationState = route
                                if (route === TaskSurfaceDecision.AskRequired) {
                                    val location = frozen.location
                                    locationQuestion = location?.let { it.adapter?.askFromUser(it.request) }
                                } else if (route is TaskSurfaceDecision.Ready) submit(frozen)
                            }
                        }) locationState = TaskSurfaceDecision.NotExecuted("CLOCK_LOCATION_UNAVAILABLE", "无法准备执行位置")
                    }
                }
            Button(enabled = editable && selected != null && text.isNotBlank() &&
                !(selected == PlatformActionKind.WIFI && Build.VERSION.SDK_INT >= 29),
                modifier = Modifier.testTag("platform-action-preview").semantics {
                    this[RetainedPlatformActionSubmitAction] = originalSubmit
                }, onClick = originalSubmit) { Text("执行本次精确动作") }
        }
    }
    preview?.let { frozen ->
        val location = frozen.location
        val question = locationQuestion
        val adapter = location?.adapter
        if (question != null && location != null && adapter != null) {
            TaskSurfaceLocationDialog(adapter, location.request, question, onResolved = {
                locationQuestion = null
                locationState = location.decision()
                if (locationState is TaskSurfaceDecision.Ready) submit(frozen)
            })
        } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(frozen.action.preview)
            if (sending) Text("正在提交系统操作。")
            else if (frozen.requiresLocation) {
                val state = locationState
                if (state == null) Text("正在准备执行位置；位置就绪后执行原提交，无需再次许可。")
                else if (state is TaskSurfaceDecision.NotExecuted) Text("${state.code}：${state.message}")
            }
            TextButton(onClick = {
                controller.rejectPlatformAction(frozen); preview = null; sending = false
            }, modifier = Modifier.testTag("platform-action-cancel")) { Text("取消 / 停止原提交") }
        }
    }
}
