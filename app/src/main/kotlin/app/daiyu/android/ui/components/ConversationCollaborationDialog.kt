package app.daiyu.android.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.*
import app.daiyu.android.delegation.ConversationSubAgentPreferences.WriteResult
import app.daiyu.android.ui.components.subagent.*
import app.daiyu.android.ui.haptics.toggleable

internal class OwnerBoundPopup<Owner>(val owner: Owner) {
    private var active: Any? = null
    fun open(): Any = Any().also { active = it }
    fun dismiss() { active = null }
    fun isCurrent(ticket: Any?, current: OwnerBoundPopup<Owner>): Boolean = ticket != null && current === this && active === ticket
    fun dispatch(ticket: Any?, current: OwnerBoundPopup<Owner>, action: () -> Unit): Boolean {
        if (!isCurrent(ticket, current)) return false
        action(); return true
    }
}

/** One opening owns one in-memory session. Only the main sheet's Done action commits it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationCollaborationDialog(
    show: Boolean,
    conversationId: String?,
    onDismiss: () -> Unit,
    enabled: Boolean = true,
    onEnabledChange: (Boolean) -> Unit = {},
    taskRunning: Boolean = false,
    ownerMatches: () -> Boolean = { true },
    repositoryFactory: (() -> ConversationSubAgentPreferences)? = null,
    modelSource: SubAgentModelSource = SubAgentModelSource.Empty,
    onOpenRoom: (() -> Unit)? = null,
) {
    if (!show) return
    val context = LocalContext.current.applicationContext
    val repository = remember {
        repositoryFactory?.invoke() ?: ConversationSubAgentPreferences(context.getSharedPreferences("subagent_configuration", 0))
    }
    val latestId by rememberUpdatedState(conversationId)
    val latestMatches by rememberUpdatedState(ownerMatches)
    val latestRunning by rememberUpdatedState(taskRunning)
    val latestDismiss by rememberUpdatedState(onDismiss)
    key(conversationId, repository, modelSource) {
        var closed by remember { mutableStateOf(false) }
        if (!closed) {
            val ownsDialog = { !closed && latestId == conversationId && latestMatches() }
            val canEdit = { ownsDialog() && !latestRunning }
            val source = remember {
                conversationId?.takeIf { it.isNotBlank() }?.let {
                    ConversationSubAgentEditor(SubAgentConfigKey.Conversation(it), repository, modelSource, canEdit)
                }
            }
            val editor = remember(source) { source?.beginSession() }
            DisposableEffect(editor) {
                onDispose { editor?.dispose(); source?.dispose() }
            }
            if (ownsDialog()) {
                val dismiss = {
                    if (ownsDialog() && editor?.isDisposed != true) {
                        closed = true
                        latestDismiss()
                    }
                }
                CompositionLocalProvider(LocalConversationAgentStyle provides true, LocalRippleConfiguration provides null) {
                    WithoutPressRipple {
                        ConversationAgentTypography {
                            CollaborationSheet(editor, modelSource, canEdit, dismiss, onOpenRoom)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollaborationSheet(editor: ConversationSubAgentEditor?, modelSource: SubAgentModelSource,
    canEdit: () -> Boolean, dismiss: () -> Unit, onOpenRoom: (() -> Unit)?) {
    val state = editor?.observe()
    val opened = remember(editor) { (state as? SubAgentEditorState.Loaded)?.config }
    // Keep the scoped editor and any open profile draft mounted through a recoverable failure.
    var lastLoaded by remember(editor) { mutableStateOf<ConversationSubAgentConfig?>(null) }
    val loaded = (state as? SubAgentEditorState.Loaded)?.config
    SideEffect { if (loaded != null) lastLoaded = loaded }
    val current = loaded ?: lastLoaded
    ConversationAgentSheet(dismiss, useDefaultHeight = true,
        modifier = Modifier.testTag("subagent-collaboration-card")) {
        Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp)) {
            val showRoom = onOpenRoom != null && opened?.mode == CollaborationKind.PEER && opened == loaded
            CollaborationTitle("本会话协作", roomEnabled = canEdit(), onRoom = if (!showRoom) null else ({
                if (canEdit() && editor?.enabled == true && (editor.state as? SubAgentEditorState.Loaded)?.config == opened)
                    onOpenRoom?.invoke()
                Unit
            }))
            if (editor != null && current != null) {
                // Retire callbacks across running transitions without throwing away the session.
                key(editor, current.mode, current.presetApplicationToken, canEdit()) {
                    CollaborationPanel(editor, state, current, modelSource, canEdit, dismiss)
                }
            } else {
                Column(Modifier.fillMaxWidth().weight(1f).testTag("subagent-collaboration-body")
                    .verticalScroll(rememberScrollState())) {
                    if (editor == null) {
                        Text("尚未选择会话", Modifier.fillMaxWidth().testTag("subagent-no-conversation").padding(vertical = 16.dp),
                            fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    } else {
                        CollaborationStatus(state, canEdit()) {
                            if (canEdit() && !editor.isDisposed) editor.retry()
                        }
                    }
                }
                CollaborationFooter {
                    ConversationAgentButton("关闭", primary = true,
                        modifier = Modifier.weight(1f).fillMaxHeight().testTag("subagent-collaboration-done"), onClick = dismiss)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CollaborationPanel(editor: ConversationSubAgentEditor, state: SubAgentEditorState?,
    current: ConversationSubAgentConfig, modelSource: SubAgentModelSource, canEdit: () -> Boolean, dismiss: () -> Unit) {
    val chooser = remember { OwnerBoundPopup(editor.owner) }
    var ticket by remember { mutableStateOf<Any?>(null) }
    val scoped = remember { editor.scoped(current.presetApplicationToken) { canEdit() && ticket == null } }
    DisposableEffect(scoped) { onDispose { chooser.dismiss(); scoped.dispose() } }
    val scopedState = scoped.observe()
    val config = (scopedState as? SubAgentEditorState.Loaded)?.config ?: current
    val providers by modelSource.providers.collectAsState()
    var addedDraft by remember { mutableStateOf<SubAgentProfileDraftSession?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val draftAllowed = { canEdit() && !scoped.isDisposed && ticket == null }
    val ready = { draftAllowed() && addedDraft == null && editor.enabled && scoped.enabled }
    val retry = {
        if (draftAllowed()) {
            error = null
            editor.retry()
            scoped.retry()
        }
    }
    val enabled = ready()
    CollaborationModes(current.mode, enabled) { next ->
        if (next != current.mode && ready()) {
            error = if (editor.switchMode(next) is WriteResult.Saved) null else "未能切换协作模式，请重试。"
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("subagent-collaboration-auto")
        .toggleable(value = current.enabled, enabled = enabled, role = Role.Switch, onValueChange = { value ->
            if (ready()) {
                error = if (editor.setEnabled(value) is WriteResult.Saved) null else "未能更改开关，请重试。"
            }
        }), verticalAlignment = Alignment.CenterVertically) {
        Text(if (current.mode == CollaborationKind.PEER) "自动组队" else "自动委派",
            Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = 15.sp)
        CollaborationSwitch(current.enabled, enabled)
    }
    CompositionLocalProvider(LocalConversationSubAgentEditor provides scoped) {
        // Keep the footer pinned, but let Add follow short lists instead of filling the gap above it.
        Column(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("subagent-collaboration-body")
                .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CollaborationStatus(if (state is SubAgentEditorState.Loaded) scopedState else state, canEdit(), retry)
                config.profiles.forEach { profile ->
                    key(profile.id) {
                        SubAgentProfileRow(profile, providers, enabled = enabled, draftAllowed = draftAllowed(), draftRetry = retry)
                    }
                }
            }
            CollaborationAddMember(enabled) {
                if (ready()) addedDraft = SubAgentProfileDraftSession.open(scoped)
            }
        }
        addedDraft?.let { session ->
            SubAgentProfileConfigDialog(session, scoped, providers, enabled = draftAllowed(), onDismiss = {
                session.dismiss()
                if (addedDraft === session) addedDraft = null
            }, onRetry = retry)
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    CollaborationFooter {
        ConversationAgentButton("切换协作组", enabled, modifier = Modifier.weight(1f).fillMaxHeight().testTag("collaboration-switch-group")) {
            if (ready()) ticket = chooser.open()
        }
        ConversationAgentButton("完成", enabled, primary = true,
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("subagent-collaboration-done")) {
            if (ready()) {
                if (editor.saveSession() is WriteResult.Saved) dismiss()
                else error = "本会话协作未保存，请检查配置后重试。"
            }
        }
    }
    ticket?.let { opening ->
        val close: () -> Unit = {
            chooser.dispatch(opening, chooser) { chooser.dismiss(); ticket = null }
        }
        val isCurrent = {
            val live = (editor.state as? SubAgentEditorState.Loaded)?.config
            chooser.isCurrent(opening, chooser) && !scoped.isDisposed && canEdit() && editor.enabled &&
                live != null && live.mode == current.mode && live.presetApplicationToken == current.presetApplicationToken
        }
        if (isCurrent()) {
            CollaborationGroupPicker(editor, current, isCurrent, close)
        } else {
            LaunchedEffect(opening) { close() }
        }
    }
}

@Composable
private fun CollaborationAddMember(enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().testTag("subagent-collaboration-add-row").padding(top = 3.dp, bottom = 4.dp)) {
        ConversationAgentIconButton(enabled = enabled, onClick = onClick,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("subagent-collaboration-add")) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val accent = conversationAgentColors().accent
                Icon(Icons.Rounded.Add, null, Modifier.size(19.dp), tint = accent)
                Text("添加成员", color = accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun CollaborationGroupPicker(editor: ConversationSubAgentEditor, current: ConversationSubAgentConfig,
    isCurrent: () -> Boolean, dismiss: () -> Unit) {
    val directory = rememberSubAgentPresetDirectory(editor.repository)
    var error by remember { mutableStateOf<String?>(null) }
    ConversationAgentSheet(dismiss, useDefaultHeight = true, modifier = Modifier.testTag("subagent-collaboration-chooser")) {
        Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp)) {
            CollaborationTitle("选择协作组")
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val groups = directory.entries.filter { it.config.mode == current.mode }
                when {
                    directory.loading || directory.error != null -> SubAgentPresetDirectoryStatus(directory)
                    groups.isEmpty() -> Text("暂无可选组", Modifier.fillMaxWidth().testTag("subagent-no-presets")
                        .padding(vertical = 16.dp), textAlign = TextAlign.Center, color = conversationAgentColors().accent)
                    else -> groups.forEach { preset ->
                        key(preset.id) {
                            val selected = current.appliedPresetId == preset.id
                            val canApply = {
                                isCurrent() && !directory.loading && directory.error == null &&
                                    directory.entries.any { it.id == preset.id && it.config.mode == current.mode }
                            }
                            // Only the selected row summarizes live members; the directory remains read-only.
                            val card = if (selected) preset.copy(config = current.group()) else preset
                            SubAgentPresetCard(card, enabled = true, actionLabel = "应用协作组${preset.name}",
                                selected = selected, onClick = {
                                    if (canApply()) {
                                        // Reapplying the selected template would overwrite local member edits.
                                        if (selected || editor.applyPreset(preset.id, canApply) is WriteResult.Saved) dismiss()
                                        else error = "未能切换协作组，已保留当前配置，请重试。"
                                    }
                                })
                        }
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider(color = conversationAgentColors().line)
            ConversationAgentButton("取消", modifier = Modifier.fillMaxWidth().padding(top = 10.dp), onClick = dismiss)
        }
    }
}

@Composable
private fun CollaborationStatus(state: SubAgentEditorState?, canEdit: Boolean, retry: () -> Unit) {
    when {
        state is SubAgentEditorState.Error -> {
            Text("本会话配置保存或读取失败：${state.reason}", color = MaterialTheme.colorScheme.error)
            ConversationAgentButton("重试恢复配置", enabled = canEdit, onClick = retry)
        }
        state == SubAgentEditorState.Loading -> Text("正在读取本会话配置…")
        !canEdit -> Text("主代理尚未停止，暂不可编辑本会话配置。")
    }
}

@Composable
private fun CollaborationTitle(title: String, roomEnabled: Boolean = true, onRoom: (() -> Unit)? = null) {
    // Always stack the handle and the title. Only the trailing action shares the title row.
    Column(Modifier.fillMaxWidth()) {
        ConversationAgentHandle()
        Box(Modifier.fillMaxWidth().padding(bottom = if (onRoom == null) 12.dp else 4.dp),
            contentAlignment = Alignment.Center) {
            Text(title, Modifier.padding(horizontal = if (onRoom == null) 0.dp else 48.dp)
                .heightIn(min = 29.dp).testTag("collaboration-title"),
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            if (onRoom != null) {
                ConversationAgentIconButton(onClick = onRoom, enabled = roomEnabled,
                    modifier = Modifier.align(Alignment.CenterEnd).size(48.dp).testTag("open-peer-chat")) {
                    Icon(Icons.Rounded.ChatBubbleOutline, "协作现场", Modifier.size(22.dp), tint = conversationAgentColors().accent)
                }
            }
        }
    }
}

@Composable
private fun CollaborationFooter(content: @Composable RowScope.() -> Unit) {
    HorizontalDivider(Modifier.testTag("subagent-collaboration-footer-divider"), color = conversationAgentColors().line)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = 10.dp).testTag("subagent-collaboration-footer"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
}
