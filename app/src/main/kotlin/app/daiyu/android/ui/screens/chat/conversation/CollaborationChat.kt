package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.daiyu.android.ChatController
import app.daiyu.android.assistants.AssistantReplyIdentity
import app.daiyu.android.delegation.*
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.AssistantDisplay
import app.daiyu.android.ui.components.resolveSubAgentProfileConfig
import app.daiyu.android.ui.components.ConversationCollaborationDialog
import app.daiyu.android.ui.haptics.clickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

internal data class PeerExchange(val task: ChildTaskRecord, val status: SubAgentStatusRow, val progress: String, val canAppend: Boolean) {
    val key get() = subAgentStatusItemKey(task.owner)
}

/** Sources are persisted task prompts and real responses. No inferred member-to-member messages. */
internal fun peerExchanges(owner: String, records: List<ChildTaskRecord>, live: List<RetainedChildTask>,
    progress: (ChildRunOwner) -> String): List<PeerExchange> {
    val tasks = records.asReversed().associateByTo(linkedMapOf()) { it.owner }
    for (snapshot in live) {
        if (!snapshot.settled || snapshot.record.owner !in tasks) tasks[snapshot.record.owner] = snapshot.record
    }
    val peers = tasks.values.filter { it.owner.conversationId == owner && it.originalRole == ChildModelRole.PEER }
    val active = live.filter { it.record.owner.conversationId == owner && it.record.originalRole == ChildModelRole.PEER &&
        (!it.settled || it.journalUnconfirmed) }
    val states = subAgentStatusRows(peers, active).associateBy { it.owner }
    return peers.map { record ->
        val status = states.getValue(record.owner)
        val liveTask = active.singleOrNull { it.record.owner == record.owner }
        val mayAppend = status.completed || liveTask != null && !liveTask.journalUnconfirmed && !liveTask.settled &&
            !liveTask.stopRequested && !liveTask.configurationPaused && !liveTask.contextLimited &&
            record.status in setOf(ChildTaskStatus.RUNNING, ChildTaskStatus.QUEUED)
        PeerExchange(record, status, if (liveTask != null && !liveTask.journalUnconfirmed && record.status == ChildTaskStatus.RUNNING)
            progress(record.owner).takeLast(4096) else "", mayAppend && record.profileId == record.assignedProfileId)
    }
}

@Composable
internal fun CollaborationChatHost(controller: ChatController, owner: String,
    repository: ConversationSubAgentPreferences, source: SubAgentModelSource, dismiss: () -> Unit, current: () -> Boolean) {
    val key = remember(owner) { SubAgentConfigKey.Conversation(owner) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active by rememberUpdatedState(current)
    val config by remember(key, repository) { repository.flow(key) }.collectAsState(initial = null)
    val providers by source.providers.collectAsState()
    var exchanges by remember(key) { mutableStateOf<List<PeerExchange>?>(null) }
    var error by remember(key) { mutableStateOf(false) }
    var settings by remember(key) { mutableStateOf(false) }
    val refresh = remember(key) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(controller, key, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val changed: () -> Unit = { refresh.trySend(Unit); Unit }
            controller.observe(changed)
            try {
                changed()
                for (event in refresh) {
                    val next = withContext(Dispatchers.IO) { runCatching {
                        val id = ConversationId(owner)
                        peerExchanges(owner, controller.childTasks(id, 20), controller.liveChildTasks(id), controller::childTaskProgress)
                    } }
                    exchanges = next.getOrNull()
                    error = next.isFailure
                    delay(350) // Coalesce token notifications while this room is visible.
                }
            } finally { controller.unobserve(changed) }
        }
    }
    val saved = config ?: return
    if (saved.mode != CollaborationKind.PEER) {
        LaunchedEffect(key) { dismiss() }
        return
    }
    CollaborationRoomWindow(dismiss) {
        key(key, saved.presetApplicationToken) {
            CollaborationChat(saved, exchanges, providers, error, dismiss, { if (active()) settings = true },
                retry = { refresh.trySend(Unit) }, enabled = active() && !settings) { command ->
                if (!active() || command.source.owner.conversationId != owner) ChildTaskCommandReceipt.Rejected("child_source_stale")
                else withContext(Dispatchers.IO) {
                    if (repository.snapshot(key) != saved) ChildTaskCommandReceipt.Rejected("child_model_configuration_changed")
                    else controller.directChildTask(command)
                }.also { refresh.trySend(Unit) }
            }
        }
        ConversationCollaborationDialog(settings, owner, { settings = false }, taskRunning = !active(),
            ownerMatches = { active() }, repositoryFactory = { repository }, modelSource = source)
    }
}

@Composable
internal fun CollaborationRoomWindow(dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dark = LocalAppearanceDark.current
        SideEffect {
            if (window != null) {
                val bars = WindowCompat.getInsetsController(window, window.decorView)
                bars.isAppearanceLightStatusBars = !dark
                bars.isAppearanceLightNavigationBars = !dark
            }
        }
        content()
    }
}

private enum class RoomTab(val label: String) { MESSAGES("消息"), TASKS("任务"), MEMBERS("成员") }

@Composable
internal fun CollaborationChat(config: ConversationSubAgentConfig, exchanges: List<PeerExchange>?,
    providers: List<SubAgentProvider>, failed: Boolean, dismiss: () -> Unit, settings: () -> Unit,
    retry: () -> Unit, enabled: Boolean, send: suspend (ChildTaskCommand) -> ChildTaskCommandReceipt) {
    val palette = chatChromeColors()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(RoomTab.MESSAGES) }
    var filter by remember { mutableStateOf<String?>(null) }
    var conclusions by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ChildRunOwner?>(null) }
    var draft by remember { mutableStateOf(ComposerUi(voiceModes = emptySet(), draftOwnerKey = "peer-room")) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var unconfirmed by remember { mutableStateOf(false) }
    val rows = exchanges.orEmpty()
    val target = rows.singleOrNull { it.task.owner == selected && it.canAppend }
    val member = config.profiles.singleOrNull { it.id == target?.task?.assignedProfileId && it.isPeer }
    val model = member?.let { resolveSubAgentProfileConfig(it, providers) }
    val available = enabled && !busy && config.enabled && member != null && model != null && !unconfirmed
    fun choose(entry: PeerExchange) {
        if (busy || !enabled || !entry.canAppend) return
        selected = entry.task.owner
        filter = entry.task.assignedProfileId
        conclusions = false
        tab = RoomTab.MESSAGES
        if (!unconfirmed) notice = null
    }
    val actions = ChatScreenActions(onMenuAction = { if (it == ChatMenuAction.COLLABORATION) settings() },
        onModelClick = settings, onOpenReasoning = settings, onOpenAssistant = { tab = RoomTab.MEMBERS },
        messageActionsEnabled = false, historyActionsReadOnly = true,
        onProjectedDraftEdit = { previous, next, start, end ->
            if (!enabled || busy || unconfirmed || previous != draft.text) false else {
                draft = draft.copy(text = next, selectionStart = start, selectionEnd = end, draftRevision = draft.draftRevision + 1)
                true
            }
        }, onTextChange = { text -> if (!busy && !unconfirmed) draft = draft.copy(text = text,
            selectionStart = text.length, selectionEnd = text.length, draftRevision = draft.draftRevision + 1) },
        onSelectionChange = { start, end -> draft = draft.copy(selectionStart = start, selectionEnd = end) },
        onSend = { text ->
            if (available && !busy && !unconfirmed && target != null && selected == target.task.owner &&
                text == draft.text && text.isNotBlank()) {
                if (text.length > 4096) notice = "追加消息不能超过 4096 个字符" else {
                    val command = ChildTaskCommand(UUID.randomUUID().toString(), target.task,
                        ChildTaskCommandKind.APPEND, target.task.assignedProfileId, text)
                    busy = true
                    scope.launch {
                        val receipt = try { send(command) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: Exception) { ChildTaskCommandReceipt.Unconfirmed("child_command_unconfirmed") }
                        when (receipt) {
                            is ChildTaskCommandReceipt.Accepted -> {
                                selected = receipt.task.owner
                                draft = draft.copy(text = "", selectionStart = 0, selectionEnd = 0, draftRevision = draft.draftRevision + 1)
                                notice = null
                            }
                            is ChildTaskCommandReceipt.Rejected -> notice = "未追加，请检查成员和任务状态"
                            is ChildTaskCommandReceipt.Unconfirmed -> {
                                unconfirmed = true
                                notice = "发送结果未确认，请勿重复发送。请先查看任务记录。"
                            }
                        }
                        busy = false
                    }
                }
            }
        })
    Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).safeDrawingPadding()
        .imePadding().testTag("peer-chat")) {
        ChatTopBar("协作现场", actions, assistantLabel = config.appliedPresetName ?: "平级协作",
            modelLabel = "${config.profiles.size} 位成员", onBack = dismiss)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            RoomTab.entries.forEach { page ->
                val active = page == tab
                Column(Modifier.weight(1f).clickable { tab = page }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(page.label, color = if (active) palette.accent else palette.toolbar,
                        modifier = Modifier.padding(vertical = 10.dp), fontSize = 15.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    Box(Modifier.size(28.dp, 3.dp).clip(RoundedCornerShape(2.dp))
                        .background(if (active) palette.accent else androidx.compose.ui.graphics.Color.Transparent))
                }
            }
        }
        HorizontalDivider(color = palette.line)
        if (tab == RoomTab.MESSAGES) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoomFilter("全部", filter == null && !conclusions) { filter = null; conclusions = false }
                RoomFilter("只看结论", conclusions) { conclusions = !conclusions }
                config.profiles.forEach { profile -> RoomFilter(profile.name, filter == profile.id) {
                    filter = if (filter == profile.id) null else profile.id
                } }
            }
        }
        val visible = if (tab == RoomTab.MESSAGES) rows.filter {
            (filter == null || it.task.assignedProfileId == filter) && (!conclusions || it.status.completed)
        } else rows
        val list = key(tab, filter, conclusions) { rememberLazyListState() }
        LaunchedEffect(list, visible.lastOrNull()?.key) {
            if (tab == RoomTab.MESSAGES && visible.isNotEmpty() && (list.firstVisibleItemIndex == 0 &&
                list.firstVisibleItemScrollOffset == 0 || !list.canScrollForward)) list.scrollToItem(visible.lastIndex)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            when {
                tab == RoomTab.MEMBERS -> {
                    if (config.profiles.isEmpty()) item { Text("还没有成员，点右上角添加", color = palette.toolbar) }
                    items(config.profiles, key = { it.id }) { profile ->
                        val latest = rows.lastOrNull { it.task.assignedProfileId == profile.id && it.canAppend }
                        val label = resolveSubAgentProfileConfig(profile, providers)?.modelDisplayName ?: "模型不可用"
                        RoomLine(profile.name, label, if (latest != null) "追加消息" else "配置") {
                            if (latest != null) choose(latest) else settings()
                        }
                    }
                }
                failed -> item { Text("任务读取失败，点此重试", Modifier.clickable { retry() }, color = palette.toolbar) }
                exchanges == null -> item { Text("正在读取协作消息…", color = palette.toolbar) }
                visible.isEmpty() -> item { Text(if (conclusions) "暂无结论" else if (filter != null) "这位成员还没有消息"
                    else "暂无协作消息。回到主会话发起协作后，可在这里查看和追问。", color = palette.toolbar) }
                tab == RoomTab.TASKS -> items(visible.asReversed(), key = { it.key }) { entry ->
                    RoomLine(entry.status.agent, entry.task.prompt, entry.status.status) { choose(entry) }
                }
                else -> items(visible, key = { it.key }) { entry ->
                    val task = entry.task
                    Column(Modifier.fillMaxWidth().testTag("peer-exchange:${task.owner.childRunId}")) {
                        if (!conclusions) {
                            Text("发给 ${entry.status.agent}", Modifier.align(Alignment.End).padding(bottom = 4.dp),
                                color = palette.toolbar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            UserTurn(ChatTurnUi.User("${entry.key}:prompt", task.prompt), actions, showActions = false)
                            Spacer(Modifier.height(12.dp))
                        }
                        val answer = if (entry.status.completed) task.text else entry.progress.ifBlank { entry.status.status }
                        AssistantTurn(ChatTurnUi.Assistant("${entry.key}:answer", finalText = answer,
                            assistantIdentity = AssistantReplyIdentity(task.assignedProfileId, entry.status.agent)),
                            actions, showActions = false)
                        if (entry.canAppend && config.profiles.any { it.id == task.assignedProfileId }) {
                            Text(if (selected == task.owner) "正在回复此条" else "回复此条",
                                Modifier.clip(RoundedCornerShape(8.dp)).clickable { choose(entry) }.padding(8.dp),
                                color = palette.accent, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
        if (tab == RoomTab.MESSAGES) {
            val hint = notice ?: when {
                !config.enabled -> "自动组队已关闭"
                selected != null && member == null && !busy -> "原任务不可用，请重新选择"
                member != null && model == null -> "当前模型不可用，请重新选择文本模型"
                target != null -> "回复：${target.task.prompt}"
                else -> null
            }
            if (hint != null) Text(hint, Modifier.padding(horizontal = 20.dp), color = palette.toolbar,
                maxLines = if (notice != null) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
            ChatComposer(draft.copy(enabled = enabled && !busy && !unconfirmed, editingMessageBlocked = !available,
                assistantLabel = member?.name ?: "选择成员", modelLabel = model?.modelDisplayName ?: "成员模型",
                reasoningLabel = member?.reasoning?.displayName ?: "默认"), actions, peerReply = true,
                assistant = member?.let { AssistantDisplay(it.id, it.name) })
        }
    }
}

@Composable
private fun RoomFilter(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = chatChromeColors()
    Text(label, Modifier.widthIn(max = 160.dp).clip(RoundedCornerShape(16.dp))
        .background(if (selected) colors.accent.copy(alpha = .15f) else colors.line.copy(alpha = .5f))
        .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 7.dp),
        color = if (selected) colors.accent else colors.toolbar, fontSize = 13.sp,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun RoomLine(name: String, detail: String, status: String, click: () -> Unit) {
    val colors = chatChromeColors()
    Row(Modifier.fillMaxWidth().clickable { click() }.padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, color = colors.text, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = colors.toolbar, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(status, color = colors.accent, fontSize = 13.sp)
    }
}
