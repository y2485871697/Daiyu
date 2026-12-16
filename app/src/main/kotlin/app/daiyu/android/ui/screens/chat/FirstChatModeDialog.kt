package app.daiyu.android.ui.screens.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.daiyu.android.ChatApplication
import app.daiyu.android.runningmode.*
import app.daiyu.android.shizuku.ShizukuAvailability
import app.daiyu.android.ui.components.DaiyuDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Ink = Color(0xFF36333F)
private val Sub = Color(0xFF706779)
private val Mauve = Color(0xFF8F7D9E)
private val Tile = Color(0xFFF3F1F6)
private val RunningMode.title get() = when (this) {
    RunningMode.NORMAL -> "普通模式"
    RunningMode.ROOT -> "Root"
    RunningMode.SHIZUKU -> "Shizuku"
}

@Composable
internal fun FirstChatModeDialog(store: RunningModeStore, authorization: RunningModeAuthorization? = null) {
    val app = LocalContext.current.applicationContext as ChatApplication
    val auth = remember(authorization, app) { authorization ?: AndroidRunningModeAuthorization(app.shizuku) }
    val editor = remember(store, auth) { RunningModeEditor(store, auth) }
    DisposableEffect(editor) { onDispose { editor.close() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val state by editor.state.collectAsState()
    var choice by rememberSaveable { mutableStateOf<RunningMode?>(null) }
    var rootVisible by remember { mutableStateOf<Boolean?>(null) }
    var service by remember { mutableStateOf<ShizukuAvailability?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val busy = state.pending != null
    // Detect availability only. A visible executable is NOT proof of permission;
    // an actual UID check may prompt, so it belongs exclusively to the confirm action.
    LaunchedEffect(lifecycle, app) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val status = withContext(Dispatchers.IO) {
                runCatching { AndroidRunningModeAuthorization.rootExecutable() != null }.getOrNull() to
                    runCatching { app.shizuku.refresh().availability }.getOrNull()
            }
            if (choice == RunningMode.ROOT && status.first == true && editor.state.value.pending == null &&
                editor.state.value.rootFailure != null && editor.state.value.rootFailure != "保存失败") error = null
            rootVisible = status.first
            service = status.second
        }
    }
    fun confirm() {
        val requested = choice ?: return
        if (editor.state.value.pending != null || store.hasSelection.value ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        error = null
        scope.launch {
            editor.select(requested) { lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED } }
            if (store.hasSelection.value) return@launch
            val failure = editor.state.value
            error = when {
                "保存失败" in listOf(failure.normalFailure, failure.rootFailure, failure.shizukuFailure) ->
                    "未能保存运行模式，请重试。"
                requested == RunningMode.ROOT -> "未验证到 Root 权限，请检查授权后重试。"
                else -> "未获得 Shizuku 权限，请检查服务和授权后重试。"
            }
        }
    }
    DaiyuDialog(onDismissRequest = {}, properties = DialogProperties(
        dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false,
    )) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp).widthIn(max = 366.dp)
            .fillMaxWidth().clip(RoundedCornerShape(30.dp)).background(Color.White)
            .testTag("first-mode").verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            ModeIllustration(choice)
            Text("选择运行模式", color = Ink, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold)
            Text("之后可在设置中随时切换", Modifier.padding(top = 5.dp, bottom = 17.dp),
                color = Sub, fontSize = 13.sp, lineHeight = 19.sp)
            Column(Modifier.padding(horizontal = 17.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RunningMode.entries.forEach { mode ->
                    val badge = when (mode) {
                        RunningMode.NORMAL -> "推荐"
                        RunningMode.ROOT -> when {
                            error != null && choice == mode && state.rootFailure != null && state.rootFailure != "保存失败" -> "未授权"
                            rootVisible == false -> "未授权"
                            else -> "待验证"
                        }
                        RunningMode.SHIZUKU -> when (service) {
                            ShizukuAvailability.AUTHORIZED -> "已授权"
                            ShizukuAvailability.PERMISSION_REQUIRED -> "未授权"
                            ShizukuAvailability.UNSUPPORTED -> "不支持"
                            null -> "待验证"
                            else -> "未连接"
                        }
                    }
                    ModeRow(mode, choice == mode, !busy, badge) { choice = mode; error = null }
                }
            }
            error?.let { Text(it, Modifier.padding(horizontal = 20.dp).padding(top = 10.dp),
                color = Color(0xFF984640), fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center) }
            val label = when {
                busy -> if (choice == RunningMode.NORMAL) "正在保存…" else "正在验证…"
                choice == null -> "请选择运行模式"
                choice == RunningMode.NORMAL -> "使用普通模式"
                else -> "验证并使用 ${choice?.title}"
            }
            val enabled = choice != null && !busy
            Box(Modifier.padding(horizontal = 18.dp).padding(top = 17.dp, bottom = 20.dp)
                .fillMaxWidth().heightIn(min = 50.dp).clip(CircleShape)
                .background(if (enabled) Mauve else Tile).testTag("first-mode:confirm")
                .clickable(enabled = enabled, role = Role.Button, onClick = ::confirm).padding(10.dp),
                contentAlignment = Alignment.Center) {
                Text(label, color = if (enabled) Color.White else Sub, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ModeRow(mode: RunningMode, selected: Boolean, enabled: Boolean, badge: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(19.dp)
    val icon = when (mode) {
        RunningMode.NORMAL -> DaiyuIcons.NewChat
        RunningMode.ROOT -> DaiyuIcons.Key
        RunningMode.SHIZUKU -> DaiyuIcons.Shield
    }
    val detail = when (mode) {
        RunningMode.NORMAL -> "日常聊天，无需高级权限"
        RunningMode.ROOT -> if (selected) "在 KernelSU、Magisk（面具）等管理器的「超级用户」中为代鱼授权，返回后验证。" else "在 Root 管理器中为代鱼授权"
        RunningMode.SHIZUKU -> if (selected) "请先启动 Shizuku 服务，再确认并按提示授权。" else "通过 Shizuku 服务执行命令"
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 73.dp).clip(shape)
        .then(if (selected) Modifier.background(Color(0xFFF4F0F6)).border(1.5.dp, Color(0xFFB5A6BF), shape) else Modifier)
        .testTag("first-mode:${mode.name.lowercase()}")
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(39.dp).background(if (selected) Mauve else Tile, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center) {
            DaiyuIcon(icon, null, tint = if (selected) Color.White else Mauve, size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(mode.title, Modifier.weight(1f, fill = false), color = Ink, fontSize = 16.sp,
                    lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
                Text(badge, Modifier.background(if (mode == RunningMode.NORMAL) Color(0xFFE8E0ED) else Tile,
                    RoundedCornerShape(7.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                    color = Color(0xFF695774), fontSize = 11.sp, lineHeight = 15.sp)
            }
            Text(detail, Modifier.padding(top = 4.dp), color = Sub, fontSize = 12.5.sp, lineHeight = 18.sp)
        }
        Box(Modifier.size(21.dp).then(if (selected) Modifier.background(Mauve, CircleShape)
            else Modifier.border(1.5.dp, Color(0xFFCBC3D1), CircleShape)), contentAlignment = Alignment.Center) {
            if (selected) DaiyuIcon(DaiyuIcons.Check, null, tint = Color.White, size = 16.dp)
        }
    }
}

@Composable
private fun ModeIllustration(mode: RunningMode?) {
    val icon = when (mode) {
        RunningMode.ROOT -> DaiyuIcons.Key
        RunningMode.SHIZUKU -> DaiyuIcons.Shield
        else -> DaiyuIcons.Edit
    }
    Box(Modifier.fillMaxWidth().height(124.dp).background(Brush.verticalGradient(
        listOf(Color(0xFFEDE6F0), Color.White))), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(226.dp, 112.dp)) {
            val factor = size.width / 226f
            scale(factor, factor, pivot = Offset.Zero) {
                val plate = Path().apply {
                    moveTo(103f, 15f); quadraticBezierTo(113f, 10f, 123f, 15f)
                    lineTo(163f, 34f); quadraticBezierTo(174f, 39f, 163f, 44f)
                    lineTo(123f, 63f); quadraticBezierTo(113f, 68f, 103f, 63f)
                    lineTo(63f, 44f); quadraticBezierTo(52f, 39f, 63f, 34f); close()
                }
                for (i in 2 downTo 0) translate(top = 15f * i) {
                    translate(top = 5f) { drawPath(plate, if (i == 0) Color(0xFF71607E) else Color(0xFFB8A6C1)) }
                    drawPath(plate, Brush.linearGradient(if (i == 0) listOf(Color(0xFFCAB8D4), Mauve)
                        else listOf(Color.White, Color(0xFFCEBFD7)), Offset(70f, 15f), Offset(151f, 59f)))
                    drawPath(plate, Color.White, style = Stroke(1.2f))
                }
                listOf(Offset(32f, 37f), Offset(193f, 65f)).forEach { p ->
                    drawLine(Mauve, p - Offset(0f, 6f), p + Offset(0f, 6f), 1.8f)
                    drawLine(Mauve, p - Offset(5f, 0f), p + Offset(5f, 0f), 1.8f)
                }
                drawCircle(Mauve, 2f, Offset(46f, 76f)); drawCircle(Mauve, 2.5f, Offset(180f, 29f))
            }
        }
        DaiyuIcon(icon, null, Modifier.offset(y = (-17).dp), tint = Color.White, size = 27.dp)
    }
}
