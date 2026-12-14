package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.config.ConversationSwitchMode
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryPhase as EntryPhase
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryRoute as EntryRoute
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import app.daiyu.android.ui.icons.ChatPreviewIcons
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.alpha
import app.daiyu.android.ui.components.usagePalette
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.daiyuIconColor
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class ChatMenuAction {
    LOAD_EARLIER, LOCATE_USER, BOTTOM, SEARCH, SETTINGS,
    NEW_CHAT, RENAME, INTERACTIVE_MODE, SCREEN_CONTROL, CONVERSATION_ID, EXPORT, CONTEXT_STATS,
    COMPRESS_CONTEXT, AUTO_COMPRESS, SUB_AGENT, OPEN_TERMINAL, OPEN_BROWSER, OPEN_WORKSPACE,
    ATTACH_IMAGE, ATTACH_VIDEO, ATTACH_FILE, ATTACH_FOLDER, GENERATE_IMAGE, GENERATE_VIDEO,
    VOICE_INPUT, VOICE_CHAT, VOICE_DOUBAO, COLLABORATION,
    BROWSER_TOOLS, GUI_TOOLS, MCP_TOOLS, TERMINAL_TOOLS, GENERATION_SETTINGS,
}

private data class MenuEntry(val title: String, val icon: ImageVector, val action: ChatMenuAction)

internal fun chatOverflowIconColor(action: ChatMenuAction, dark: Boolean, accent: Color): Color = when (action) {
    ChatMenuAction.NEW_CHAT -> if (dark) Color(0xFF9ABCEB) else Color(0xFF5F85B4)
    ChatMenuAction.SEARCH -> if (dark) Color(0xFFB2BBEF) else Color(0xFF747CB3)
    ChatMenuAction.INTERACTIVE_MODE -> if (dark) Color(0xFFDFA9C1) else Color(0xFFAD728E)
    ChatMenuAction.SCREEN_CONTROL -> if (dark) Color(0xFFC5B4F8) else Color(0xFF8566AE)
    ChatMenuAction.OPEN_TERMINAL -> if (dark) Color(0xFF80B3B1) else Color(0xFF568E90)
    ChatMenuAction.OPEN_BROWSER -> if (dark) Color(0xFF8CC7DF) else Color(0xFF4A819C)
    ChatMenuAction.OPEN_WORKSPACE -> if (dark) Color(0xFFC5A778) else Color(0xFF9D7845)
    ChatMenuAction.CONTEXT_STATS -> if (dark) Color(0xFF9BC8AA) else Color(0xFF567E62)
    ChatMenuAction.COMPRESS_CONTEXT -> if (dark) Color(0xFFDBAE8A) else Color(0xFFA46D49)
    ChatMenuAction.AUTO_COMPRESS -> if (dark) Color(0xFF8ACBC1) else Color(0xFF47857A)
    else -> accent
}

@Composable
internal fun ChatOverflowMenu(expanded: Boolean, onDismiss: () -> Unit, onAction: (ChatMenuAction) -> Unit,
    questionCardMode: ConversationSwitchMode = ConversationSwitchMode.ALL_OFF, interactiveModeChangeEnabled: Boolean = true,
    automaticCompression: Boolean? = null, automaticCompressionPending: Boolean = false,
    readAutomaticCompression: (() -> ChatAutomaticCompressionState)? = null,
    screenControlMode: ConversationSwitchMode = ConversationSwitchMode.ON) {
    val groups = listOf(
        listOf(
            MenuEntry("新建会话", ChatPreviewIcons.NewChat, ChatMenuAction.NEW_CHAT),
            MenuEntry("搜索记录", ChatPreviewIcons.Search, ChatMenuAction.SEARCH),
        ),
        listOf(
            MenuEntry("问答卡片", ChatPreviewIcons.QuestionCard, ChatMenuAction.INTERACTIVE_MODE),
            MenuEntry("屏幕控制", ChatPreviewIcons.Interactive, ChatMenuAction.SCREEN_CONTROL),
        ),
        listOf(
            MenuEntry("打开终端", ChatPreviewIcons.Terminal, ChatMenuAction.OPEN_TERMINAL),
            MenuEntry("打开浏览器", ChatPreviewIcons.Globe, ChatMenuAction.OPEN_BROWSER),
            MenuEntry("浏览工作区文件", ChatPreviewIcons.Document, ChatMenuAction.OPEN_WORKSPACE),
            MenuEntry("子代理状态", ChatPreviewIcons.Agents, ChatMenuAction.SUB_AGENT),
        ),
        listOf(
            MenuEntry("Token 用量", ChatPreviewIcons.Usage, ChatMenuAction.CONTEXT_STATS),
            MenuEntry("压缩会话", ChatPreviewIcons.Compress, ChatMenuAction.COMPRESS_CONTEXT),
            MenuEntry("自动压缩", ChatPreviewIcons.AutoCompress, ChatMenuAction.AUTO_COMPRESS),
        ),
    )
    val dark = MiuixTheme.colorScheme.background.luminance() < .3f
    ChatAnchoredMenu(expanded, onDismiss, Modifier.testTag("chat-overflow-menu"),
        maxHeight = null, offset = androidx.compose.ui.unit.DpOffset(5.dp, 14.dp), screenMargin = 16.dp, outsideClickFeedback = false) {
        ChatAutomaticCompressionContent(readAutomaticCompression ?: {
            ChatAutomaticCompressionState(automaticCompression, automaticCompressionPending)
        }) { compression ->
            Column(Modifier.padding(1.dp)) {
                groups.forEachIndexed { index, entries ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        color = if (dark) Color(0x1FC8B5EB) else Color(0x249280B5))
                    Column(Modifier.padding(vertical = 2.dp)) {
                        entries.forEach { entry ->
                            val mode = when (entry.action) {
                                ChatMenuAction.INTERACTIVE_MODE -> questionCardMode
                                ChatMenuAction.SCREEN_CONTROL -> screenControlMode
                                else -> null
                            }
                            val checked = compression.enabled.takeIf { entry.action == ChatMenuAction.AUTO_COMPRESS }
                            val enabled = when (entry.action) {
                                ChatMenuAction.INTERACTIVE_MODE -> interactiveModeChangeEnabled
                                ChatMenuAction.AUTO_COMPRESS -> compression.enabled != null && !compression.pending
                                else -> true
                            }
                            ChatMenuItem(entry, onClick = {
                                if (!entry.action.isOverflowSwitch) onDismiss()
                                onAction(entry.action)
                            }, checked = checked, enabled = enabled, previewStyle = true,
                                mode = mode)
                        }
                    }
                }
            }
        }
    }
}

private val ChatMenuAction.isOverflowSwitch: Boolean
    get() = this == ChatMenuAction.INTERACTIVE_MODE || this == ChatMenuAction.SCREEN_CONTROL ||
        this == ChatMenuAction.AUTO_COMPRESS

@Composable
private fun ChatMenuItem(entry: MenuEntry, onClick: () -> Unit,
    modifier: Modifier = Modifier, checked: Boolean? = null, enabled: Boolean = true, previewStyle: Boolean = false,
    mode: ConversationSwitchMode? = null) {
    val colors = chatChromeColors()
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.background.luminance() < .3f
    Row(modifier.testTag("chat-menu:${entry.action.name}").fillMaxWidth().heightIn(min = 38.dp)
        .clip(RoundedCornerShape(11.dp))
        .conversationClickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 10.dp, vertical = if (mode == null) 8.dp else 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Icon(entry.icon, null, Modifier.size(17.dp), tint = (if (previewStyle)
            chatOverflowIconColor(entry.action, dark, colors.accent) else daiyuIconColor(entry.icon))
            .copy(alpha = if (enabled) .9f else .38f))
        Column(Modifier.weight(1f)) {
            Text(entry.title, maxLines = 1,
                style = MiuixTheme.textStyles.body1.copy(fontSize = 12.sp, lineHeight = 18.sp),
                color = (if (previewStyle) colors.text else scheme.onSurface).copy(alpha = if (enabled) 1f else .38f))
            if (mode != null) Text(mode.label, fontSize = 10.sp, lineHeight = 13.sp,
                color = if (mode == ConversationSwitchMode.ON) colors.accent else colors.muted)
        }
        if (mode != null) {
            val (position, track, state) = when (mode) {
                ConversationSwitchMode.ON -> Triple(Alignment.CenterEnd, colors.accent, ToggleableState.On)
                ConversationSwitchMode.CONVERSATION_OFF -> Triple(Alignment.Center, colors.accent.copy(alpha = .45f), ToggleableState.Indeterminate)
                ConversationSwitchMode.ALL_OFF -> Triple(Alignment.CenterStart, Color(0x2E9B8CB9), ToggleableState.Off)
            }
            Box(Modifier.testTag("chat-menu-switch:${entry.action.name}").size(27.dp, 15.dp)
                .background(track, CircleShape).semantics {
                    role = Role.Switch; toggleableState = state; stateDescription = mode.label
                }) {
                Box(Modifier.align(position).padding(horizontal = 2.dp).size(11.dp).background(Color.White, CircleShape))
            }
        } else if (entry.action.isOverflowSwitch) {
            val isChecked = checked == true
            Box(Modifier.testTag("chat-menu-switch:${entry.action.name}").size(25.dp, 15.dp).background(
                if (isChecked) colors.accent else Color(0x2E9B8CB9), CircleShape)
                .semantics { role = Role.Switch; toggleableState = if (isChecked) ToggleableState.On else ToggleableState.Off }) {
                Box(Modifier.align(if (isChecked) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(horizontal = 2.dp).size(11.dp).background(
                        Color.White, CircleShape))
            }
        } else if (checked == true) {
            Icon(DaiyuIcons.Check, null, Modifier.size(13.dp), tint = colors.accent)
        } else if (entry.action == ChatMenuAction.SUB_AGENT) {
            Icon(ChatPreviewIcons.ChevronRight, null, Modifier.size(11.dp), tint = colors.toolbar.copy(alpha = .44f))
        }
    }
}

@Composable
internal fun ChatAttachmentSheet(onDismiss: () -> Unit, onAction: (ChatMenuAction) -> Unit) {
    val entries = listOf(
        MenuEntry("图片", DaiyuIcons.Image, ChatMenuAction.ATTACH_IMAGE),
        MenuEntry("视频", DaiyuIcons.Video, ChatMenuAction.ATTACH_VIDEO),
        MenuEntry("文件引用", DaiyuIcons.File, ChatMenuAction.ATTACH_FILE),
        MenuEntry("目录引用", DaiyuIcons.Folder, ChatMenuAction.ATTACH_FOLDER),
    )
    val colors = usagePalette()
    ChatSelectionSheet("附件", onDismiss, showCloseButton = false, titleFontSize = 20.sp) {
        val finishSelection = app.daiyu.android.ui.components.rememberBottomSheetAction()
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            entries.forEach { entry ->
                val tint = when (entry.action) {
                    ChatMenuAction.ATTACH_IMAGE, ChatMenuAction.ATTACH_VIDEO -> Color(0xFFB97595)
                    ChatMenuAction.ATTACH_FILE, ChatMenuAction.ATTACH_FOLDER -> Color(0xFFB08D59)
                    else -> Color(0xFF568E90)
                }
                Row(Modifier.fillMaxWidth().testTag("chat-attachment:${entry.action.name}")
                    .heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                        role = Role.Button) {
                        val route = when (entry.action) {
                            ChatMenuAction.ATTACH_FILE -> EntryRoute.FILE_PICKER
                            ChatMenuAction.ATTACH_FOLDER -> EntryRoute.FOLDER_PICKER
                            else -> null
                        }
                        if (route != null) {
                            RuntimeDiagnostics.attachmentEntry(route, EntryPhase.SHEET_CLICK)
                            android.util.Log.i("DaiyuReference", "sheet_click action=${entry.action}")
                        }
                        finishSelection {
                            if (route != null) {
                                RuntimeDiagnostics.attachmentEntry(route, EntryPhase.SHEET_DELIVER)
                                android.util.Log.i("DaiyuReference", "sheet_deliver action=${entry.action}")
                            }
                            onDismiss(); onAction(entry.action)
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(entry.icon, null, Modifier.size(24.dp).testTag("chat-attachment-icon:${entry.action.name}"), tint = tint)
                    Text(entry.title, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 24.sp, color = colors.text)
                    Icon(DaiyuIcons.ChevronRight, null, Modifier.size(18.dp).testTag("chat-attachment-chevron:${entry.action.name}").alpha(.4f), tint = colors.muted)
                }
            }
        }
    }
}

@Composable
internal fun ChatVoiceModeMenu(expanded: Boolean, onDismiss: () -> Unit, onAction: (ChatMenuAction) -> Unit,
    selected: ChatMenuAction = ChatMenuAction.VOICE_INPUT,
    available: Set<ChatMenuAction> = setOf(ChatMenuAction.VOICE_INPUT, ChatMenuAction.VOICE_CHAT, ChatMenuAction.VOICE_DOUBAO)) {
    if (!expanded) return
    val entries = listOf(
        MenuEntry("语音输入", DaiyuIcons.Voice, ChatMenuAction.VOICE_INPUT),
        MenuEntry("语音对话", DaiyuIcons.Speak, ChatMenuAction.VOICE_CHAT),
        MenuEntry("豆包实时通话", DaiyuIcons.Call, ChatMenuAction.VOICE_DOUBAO),
    ).filter { it.action in available }
    if (entries.isEmpty()) return
    val colors = usagePalette()
    val selectionBackground = colors.selectionContainer
    ChatSelectionSheet("语音功能", onDismiss, showCloseButton = false,
        titleFontSize = 20.sp) {
        Column(Modifier.testTag("chat-voice-mode-menu").fillMaxWidth().verticalScroll(rememberScrollState())) {
            entries.forEach { entry ->
                val isSelected = entry.action == selected
                Row(Modifier.fillMaxWidth().testTag("chat-menu:${entry.action.name}")
                    .heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (isSelected) selectionBackground else Color.Transparent)
                    .semantics { this.selected = isSelected }
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                        role = Role.RadioButton) { onAction(entry.action) }
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(entry.icon, null, Modifier.size(24.dp), tint = colors.accent)
                    Text(entry.title, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 24.sp,
                        color = if (isSelected) colors.selectionContent else colors.text)
                    Box(Modifier.size(22.dp).background(if (isSelected) colors.accent else Color.Transparent, CircleShape),
                        contentAlignment = Alignment.Center) {
                        if (isSelected) Icon(DaiyuIcons.Check, null, Modifier.size(14.dp), tint = colors.onPrimary)
                    }
                }
            }
        }
    }
}
