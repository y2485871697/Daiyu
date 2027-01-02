package app.daiyu.android.ui

import app.daiyu.android.ui.navigation.PageBackStack
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import app.daiyu.android.ui.haptics.material.TextButton
import app.daiyu.android.ui.haptics.material.FilledTonalButton
import app.daiyu.android.ui.haptics.material.IconButton
import app.daiyu.android.ui.haptics.material.DropdownMenuItem
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.daiyu.android.delegation.*
import app.daiyu.android.ui.components.*
import app.daiyu.android.ui.screens.settings.settingsPageBackground
import app.daiyu.android.ui.layout.horizontalCutoutPadding

@Composable
internal fun SubAgentSettingsScreen(
    onBack: () -> Unit,
    repositoryFactory: (() -> ConversationSubAgentPreferences)? = null,
    isCurrentRoute: Boolean = true,
    modelSource: SubAgentModelSource = SubAgentModelSource.Empty,
) {
    val context = LocalContext.current.applicationContext
    val repository = remember { repositoryFactory?.invoke() ?: ConversationSubAgentPreferences(context.getSharedPreferences("subagent_configuration", 0)) }
    val directory = rememberSubAgentPresetDirectory(repository)
    // The settings tab only filters the directory; no conversation is selected or updated here.
    var mode by remember { mutableStateOf(CollaborationKind.DELEGATE) }
    var selectedId by remember(mode) { mutableStateOf<String?>(null) }
    val group = directory.entries.firstOrNull { it.id == selectedId && it.config.mode == mode }
    LaunchedEffect(directory.entries, directory.loading, directory.error) {
        if (!directory.loading && directory.error == null && selectedId != null && group == null) selectedId = null
    }
    PageBackStack(group?.id) {
        if (group != null) {
            key(group.id) {
                val owner = remember(group.id) { SubAgentConfigKey.Preset(group.id) }
                val editor = remember(owner, modelSource) {
                    ConversationSubAgentEditor(owner, repository, modelSource) {
                        selectedId == owner.value && try { repository.presetExists(owner.value) } catch (_: Exception) { false }
                    }
                }
                DisposableEffect(editor) { onDispose { editor.dispose() } }
                val detailBack = { editor.dispose(); selectedId = null }
                BackHandler(enabled = isCurrentRoute, onBack = detailBack)
                CompositionLocalProvider(LocalConversationSubAgentEditor provides editor) {
                    SubAgentPresetDetail(editor, group, detailBack, isCurrentRoute, modelSource)
                }
            }
            return@PageBackStack
        }
        key(mode) {
            SubAgentPresetDirectoryPage(directory, repository, mode, select = { mode = it },
                open = { selectedId = it }, onBack = onBack)
        }
    }
}

@Composable
private fun PresetAddButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 168.dp), shape = RoundedCornerShape(50),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
        elevation = ButtonDefaults.filledTonalButtonElevation(defaultElevation = 3.dp)) {
        Text("添加$label", style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubAgentPresetDirectoryPage(
    directory: SubAgentPresetDirectory,
    repository: ConversationSubAgentPreferences,
    mode: CollaborationKind,
    select: (CollaborationKind) -> Unit,
    open: (String) -> Unit,
    onBack: () -> Unit,
) {
    val pageReturn = app.daiyu.android.ui.navigation.LocalPageBackToolbarReturn.current
    val groups = remember(directory.entries, mode) { directory.entries.filter { it.config.mode == mode } }
    val label = mode.presetLabel
    val editable = !directory.loading && directory.error == null
    var add by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf<SubAgentPreset?>(null) }
    var delete by remember { mutableStateOf<SubAgentPreset?>(null) }
    var actionsPreset by remember { mutableStateOf<SubAgentPreset?>(null) }
    var name by remember { mutableStateOf("") }
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        WithoutPressRipple {
            Scaffold(containerColor = settingsPageBackground(),
                topBar = { TopAppBar(title = { Text("代理组") }, navigationIcon = {
                    IconButton(onClick = { if (pageReturn == null) onBack() else pageReturn(onBack) }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = settingsPageBackground())) },
                floatingActionButtonPosition = FabPosition.Center,
                floatingActionButton = {
                    PresetAddButton(label, editable) { name = ""; add = true }
                }) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).horizontalCutoutPadding().padding(horizontal = 16.dp)) {
                    CollaborationModes(mode, editable, select)
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(top = 16.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!editable) item { SubAgentPresetDirectoryStatus(directory) }
                        else if (groups.isEmpty()) item {
                            Text(if (mode == CollaborationKind.PEER) "还没有协作组" else "还没有子代理组，可在设置中添加。",
                                style = MaterialTheme.typography.bodyLarge)
                        }
                        items(groups, key = { it.id }) { preset ->
                            SubAgentPresetCard(preset, editable, "编辑$label${preset.name}", settingsStyle = true,
                                onClick = { if (editable) directory.change {
                                    check(repository.presetExists(preset.id)) { "${label}不存在，请重试" }
                                    open(preset.id)
                                } },
                                trailing = {
                                    IconButton(modifier = Modifier.padding(end = 8.dp).size(48.dp), enabled = editable, onClick = {
                                        if (editable) actionsPreset = preset
                                    }) { Icon(Icons.Rounded.MoreVert, "${preset.name}组更多操作") }
                                })
                        }
                    }
                }
            }
            actionsPreset?.takeIf { editable }?.let { preset ->
                SubAgentPresetActionsSheet(preset, onDismiss = { actionsPreset = null },
                    onRename = { if (editable) { name = preset.name; rename = preset }; actionsPreset = null },
                    onDelete = { if (editable) delete = preset; actionsPreset = null })
            }
            if (add || rename != null) SubAgentPresetNameDialog(
                title = if (add) "添加$label" else "重命名", name = name,
                onNameChange = { name = it }, saveEnabled = editable && name.trim().isNotBlank(),
                onDismiss = { add = false; rename = null }, onSave = {
                    if (directory.change {
                        if (add) repository.addPreset(name.trim(), mode)
                        else check(repository.renamePreset(requireNotNull(rename).id, name.trim())) { "${label}不存在，请重试" }
                    }) { add = false; rename = null }
                })
            delete?.let { preset ->
                DaiyuDeleteConfirmDialog(
                    title = "删除这个${label}？",
                    onDismiss = { delete = null },
                    confirmEnabled = editable,
                    onConfirm = {
                        if (directory.change { check(repository.removePreset(preset.id)) { "${label}不存在，请重试" } }) delete = null
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubAgentPresetDetail(editor: ConversationSubAgentEditor, group: SubAgentPreset, onBack: () -> Unit,
    isCurrentRoute: Boolean, modelSource: SubAgentModelSource) {
    val pageReturn = app.daiyu.android.ui.navigation.LocalPageBackToolbarReturn.current
    val accent = app.daiyu.android.ui.components.subagent.conversationAgentColors().accent
    val state = editor.observe()
    val lastLoadedConfig = remember(editor) { arrayOfNulls<ConversationSubAgentConfig>(1) }
    val loadedConfig = (state as? SubAgentEditorState.Loaded)?.config
    if (loadedConfig != null) lastLoadedConfig[0] = loadedConfig
    val config = loadedConfig ?: lastLoadedConfig[0]
    val profiles = config?.profiles.orEmpty()
    val groupLabel = group.config.mode.presetLabel
    val memberLabel = if (group.config.mode == CollaborationKind.PEER) "成员" else "子代理"
    val editable = editor.enabled
    val providers by modelSource.providers.collectAsState()
    var addedDraft by remember(editor) { mutableStateOf<SubAgentProfileDraftSession?>(null) }
    var rename by remember(editor) { mutableStateOf<SubAgentProfile?>(null) }
    var delete by remember(editor) { mutableStateOf<SubAgentProfile?>(null) }
    var name by remember(editor) { mutableStateOf("") }
    LaunchedEffect(editor, editable) { if (!editable) { rename = null; delete = null } }
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        WithoutPressRipple {
            Scaffold(containerColor = settingsPageBackground(),
                topBar = { TopAppBar(title = { Text(group.name) }, navigationIcon = {
                    IconButton(onClick = { if (pageReturn == null) onBack() else pageReturn(onBack) }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = accent) }
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = settingsPageBackground())) },
                floatingActionButtonPosition = FabPosition.Center,
                floatingActionButton = {
                    PresetAddButton(memberLabel, editable) {
                        if (editor.enabled) SubAgentProfileDraftSession.open(editor)?.let { addedDraft = it }
                    }
                }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).horizontalCutoutPadding(), contentAlignment = Alignment.TopCenter) {
                    LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp)) {
                        val notice = when (state) {
                            is SubAgentEditorState.Error -> "${memberLabel}配置读取或保存失败：${state.reason}"
                            SubAgentEditorState.Loading -> "正在读取${groupLabel}配置…"
                            else -> if (!editable) "当前${groupLabel}暂不可修改。" else null
                        }
                        if (notice != null) item {
                            Text(notice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(bottom = 4.dp))
                            if (state is SubAgentEditorState.Error) TextButton(onClick = { editor.retry() }) { Text("重试恢复配置") }
                        }
                        if (config != null) {
                            items(profiles, key = { it.id }) { profile ->
                                Column(Modifier.fillMaxWidth().padding(top = 12.dp).alpha(if (editable) 1f else 0.38f)
                                    .settingsOptionCardSurface()
                                    .padding(16.dp)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (profile.isPeer) SubAgentPeerAvatar(profile)
                                            else SubAgentRoleIcon(profile, slotSize = 22.dp)
                                            Text(profile.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            var expanded by remember(editor, profile.id) { mutableStateOf(false) }
                                            LaunchedEffect(editable) { if (!editable) expanded = false }
                                            Box {
                                                IconButton(enabled = editable, onClick = { if (editor.enabled) { expanded = true } }) {
                                                    Icon(Icons.Rounded.MoreVert, "${profile.name}更多操作", tint = accent)
                                                }
                                                if (editable) SubAgentDropdownMenu(expanded, { expanded = false }) {
                                                    DropdownMenuItem(text = { Text("重命名") }, leadingIcon = { Icon(Icons.Rounded.Edit, null, tint = accent) },
                                                        onClick = { if (editor.enabled) { name = profile.name; rename = profile }; expanded = false })
                                                    DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = accent) },
                                                        onClick = { if (editor.enabled) delete = profile; expanded = false })
                                                }
                                            }
                                        }
                                        SubAgentProfileRow(profile, providers, enabled = editable, settings = true, draftAllowed = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            addedDraft?.let { session ->
                SubAgentProfileConfigDialog(session, editor, providers, enabled = isCurrentRoute, onDismiss = {
                    session.dismiss(); if (addedDraft === session) addedDraft = null
                })
            }
            rename?.let { profile ->
                if (editable) SubAgentPresetNameDialog(title = "重命名", fieldHint = "名称", name = name,
                    onNameChange = { if (editor.enabled) name = it }, saveEnabled = name.trim().isNotBlank(),
                    onDismiss = { rename = null }, onSave = {
                        if (editor.enabled && editor.updateProfile(profile.id) { it.copy(name = name.trim()) } is ConversationSubAgentPreferences.WriteResult.Saved) rename = null
                    })
            }
            delete?.let { profile ->
                if (editable) DaiyuDeleteConfirmDialog(
                    title = "删除这个${memberLabel}？",
                    onDismiss = { delete = null },
                    confirmEnabled = editable,
                    onConfirm = {
                        if (editor.enabled && editor.remove(profile.id) is ConversationSubAgentPreferences.WriteResult.Saved) delete = null
                    },
                )
            }
        }
    }
}
