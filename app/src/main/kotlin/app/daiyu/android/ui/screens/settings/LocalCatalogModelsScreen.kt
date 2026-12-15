package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.app.DaiyuPalette
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.deletionButtonColors
import app.daiyu.android.ui.layout.FloatingPageActionsLayout
import app.daiyu.android.ui.layout.WidePageContent
import app.daiyu.android.ui.layout.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyListScope
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.model.catalog.CatalogLocalEditResult
import app.daiyu.android.model.catalog.CatalogModelEdit
import app.daiyu.android.model.catalog.SavedCatalogModel
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.model.catalog.CatalogModelSelection
import app.daiyu.android.model.catalog.SavedModelCatalogPersistence
import app.daiyu.android.model.catalog.SavedModelCatalogSnapshot
import app.daiyu.android.model.catalog.selectionIndex
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.components.DaiyuTextInputDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import app.daiyu.android.ui.haptics.miuix.TextButton
import java.util.concurrent.atomic.AtomicBoolean

internal class LocalCatalogModelActions<T>(
    val currentModelId: String,
    val rename: (CatalogModelSelection<T>, String, () -> Boolean, (CatalogLocalEditResult) -> Unit) -> Unit,
    val delete: (CatalogModelSelection<T>, () -> Boolean, (CatalogLocalEditResult) -> Unit) -> Unit,
    val form: ((SavedCatalogModel<T>) -> CatalogModelEdit)? = null,
    val update: ((CatalogModelSelection<T>, CatalogModelEdit, () -> Boolean, (CatalogLocalEditResult) -> Unit) -> Unit)? = null,
    val add: ((SavedModelCatalogSnapshot<T>, CatalogModelEdit, () -> Boolean, (CatalogLocalEditResult) -> Unit) -> Unit)? = null,
    val deleteSelected: ((List<CatalogModelSelection<T>>, () -> Boolean, (CatalogLocalEditResult) -> Unit) -> Unit)? = null,
    val providerEnabled: Boolean = true,
    val choose: ((CatalogModelSelection<T>, () -> Boolean, (Boolean) -> Unit) -> Unit)? = null,
    val nativeSearchSupported: (String) -> Boolean = { false },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun <T> LocalCatalogModelsScreen(
    providerIdentity: String,
    persistence: SavedModelCatalogPersistence<T>,
    actions: LocalCatalogModelActions<T>,
    enabled: Boolean,
    onBack: () -> Unit,
    pageTitle: String = "本地模型",
    headerContent: LazyListScope.() -> Unit = {},
    more: @Composable () -> Unit = {},
    managementEndpoint: String? = null,
    fetchingModels: Boolean = false,
    onFetchModels: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    queryState: MutableState<String> = remember { mutableStateOf("") },
    scrollBehavior: ScrollBehavior = MiuixScrollBehavior(),
    backPreviewEnabled: Boolean = true,
    editingEnabled: Boolean = enabled,
    selectionState: MutableState<Set<String>?> = remember(providerIdentity, persistence) { mutableStateOf(null) },
    catalog: LocalCatalogModelState<T> = remember(providerIdentity, persistence) { LocalCatalogModelState(providerIdentity, persistence) },
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val currentEnabled by rememberUpdatedState(enabled)
    val visit = remember(providerIdentity, persistence) { AtomicBoolean(true) }
    var selectionLease by remember(providerIdentity, persistence) { mutableStateOf(app.daiyu.android.ui.components.DialogActionLease()) }
    val snapshot = catalog.snapshot
    val loaded = catalog.loaded
    var request by remember { mutableStateOf<AtomicBoolean?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf<CatalogModelSelection<T>?>(null, referentialEqualityPolicy()) }
    var editing by remember { mutableStateOf<CatalogModelSelection<T>?>(null, referentialEqualityPolicy()) }
    val selectionIndex = remember(snapshot) { snapshot?.selectionIndex().orEmpty() }
    var query by queryState
    val loadingListState = rememberLazyListState()
    val loadingScrollBehavior = MiuixScrollBehavior()
    var adding by remember { mutableStateOf<Any?>(null) }
    var addingBase by remember { mutableStateOf<SavedModelCatalogSnapshot<T>?>(null) }
    var editorStale by remember { mutableStateOf(false) }
    var savingEditor by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var deleting by remember { mutableStateOf<CatalogModelSelection<T>?>(null) }
    var selectedIds by selectionState
    var deletingSelected by remember { mutableStateOf<List<CatalogModelSelection<T>>?>(null) }
    fun current() = visit.get() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun cancel() {
        choosing = null
        selectionLease.revoke()
        request?.set(true); request = null; editing = null; deleting = null; adding = null
        selectedIds = null; deletingSelected = null; savingEditor = false
    }
    fun pause() {
        catalog.invalidate()
        choosing = null
        selectionLease.revoke()
        request?.set(true); request = null; deleting = null; savingEditor = false
        deletingSelected = null
        // New identities fence pre-pause callbacks without unmounting the form or its input.
        editing = editing?.copy()
        adding = adding?.let { Any() }
    }
    fun reconcile(value: SavedModelCatalogSnapshot<T>?) {
        val selection = editing
        val addBase = addingBase.takeIf { adding != null }
        if ((selection != null && (value == null || value.providerIdentity != selection.providerIdentity ||
                value.revision != selection.expectedRevision ||
                value.models.singleOrNull { it.id == selection.record.id } != selection.record)) ||
            (addBase != null && (value == null || value.providerIdentity != addBase.providerIdentity || value.revision != addBase.revision))) {
            editorStale = true
            notice = "目录已变化，草稿已保留；请取消后重新打开。"
        }
        selectedIds = selectedIds?.intersect(value?.models.orEmpty().map { it.id }.toSet())
    }
    fun reload(force: Boolean = true) {
        if (!current() || request != null) return
        deleting = null; deletingSelected = null
        val token = AtomicBoolean(false); request = token
        scope.launch {
            try {
                val value = catalog.load(force)
                if (current() && request === token && !token.get()) {
                    reconcile(value)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current() && request === token && !token.get()) {
                    editorStale = true; notice = "模型列表读取失败，草稿已保留；请重试"
                }
            } finally { if (request === token) request = null }
        }
    }
    fun matches(selection: CatalogModelSelection<T>) = snapshot?.let { value ->
        value.providerIdentity == selection.providerIdentity && value.revision == selection.expectedRevision &&
            value.models.singleOrNull { it.id == selection.record.id } == selection.record
    } == true
    fun submit(selection: CatalogModelSelection<T>, name: String?) {
        if (!current() || !currentEnabled || request != null || !matches(selection)) return
        editing = null; deleting = null
        val token = AtomicBoolean(false); request = token
        val cancelled = { token.get() || !visit.get() }
        val completed: (CatalogLocalEditResult) -> Unit = { result ->
            if (current() && request === token && !token.get()) {
                request = null
                notice = when (result) {
                    CatalogLocalEditResult.APPLIED -> if (name == null) "本地模型已删除" else "模型名称已保存"
                    CatalogLocalEditResult.STALE -> "目录已变化，请重新选择模型"
                    CatalogLocalEditResult.CANCELLED -> "修改已取消"
                    CatalogLocalEditResult.FAILED -> "修改未保存，请刷新后重试"
                }
                reload()
            }
        }
        try {
            if (name == null) actions.delete(selection, cancelled, completed)
            else actions.rename(selection, name, cancelled, completed)
        } catch (_: Exception) { completed(CatalogLocalEditResult.FAILED) }
    }
    fun submitSelected(selections: List<CatalogModelSelection<T>>) {
        val delete = actions.deleteSelected ?: return
        if (!current() || !currentEnabled || request != null || deletingSelected !== selections ||
            selections.isEmpty() || !selections.all(::matches)) return
        selectedIds = null; deletingSelected = null
        val token = AtomicBoolean(false); request = token
        val cancelled = { token.get() || !visit.get() }
        val completed: (CatalogLocalEditResult) -> Unit = { result ->
            if (current() && request === token && !token.get()) {
                request = null
                notice = when (result) {
                    CatalogLocalEditResult.APPLIED -> "已删除 ${selections.size} 个本地模型"
                    CatalogLocalEditResult.STALE -> "目录已变化，请重新选择模型"
                    CatalogLocalEditResult.CANCELLED -> "删除已取消"
                    CatalogLocalEditResult.FAILED -> "删除未保存，请刷新后重试"
                }
                reload()
            }
        }
        try { delete(selections, cancelled, completed) }
        catch (_: Exception) { completed(CatalogLocalEditResult.FAILED) }
    }
    fun saveForm(value: CatalogModelEdit, selection: CatalogModelSelection<T>?) {
        val base = snapshot ?: return
        if (!current() || !currentEnabled || editorStale || request != null || (selection != null && !matches(selection))) return
        if (runCatching { value.validate() }.isFailure) return
        if (selection == null && base.models.any { it.id == value.id }) { notice = "Model ID 已存在"; return }
        val token = AtomicBoolean(false); request = token; savingEditor = true
        val cancelled = { token.get() || !visit.get() }
        val complete: (CatalogLocalEditResult) -> Unit = { result ->
            if (current() && request === token && !token.get()) {
                request = null; savingEditor = false
                if (result == CatalogLocalEditResult.APPLIED) {
                    editing = null; adding = null; notice = "模型已保存"; reload()
                } else {
                    notice = "模型未保存，请重试；草稿已保留。"
                    if (result == CatalogLocalEditResult.STALE) { editorStale = true; reload() }
                }
            }
        }
        try {
            if (selection == null) actions.add?.invoke(base, value, cancelled, complete)
                ?: complete(CatalogLocalEditResult.FAILED)
            else actions.update?.invoke(selection, value, cancelled, complete)
                ?: complete(CatalogLocalEditResult.FAILED)
        } catch (_: Exception) { complete(CatalogLocalEditResult.FAILED) }
    }
    DisposableEffect(lifecycle, visit) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { resumed = false; pause() }
            if (event == Lifecycle.Event.ON_RESUME && !resumed) { selectionLease = app.daiyu.android.ui.components.DialogActionLease(); resumed = true; reload(force = false) }
        }
        lifecycle.addObserver(observer)
        onDispose {
            visit.set(false); selectionLease.revoke(); request?.set(true); request = null
            lifecycle.removeObserver(observer)
        }
    }
    LaunchedEffect(visit) { reload(force = false) }
    LaunchedEffect(catalog, snapshot, loaded, catalog.failed) {
        // A null snapshot is authoritative only after a successful read.
        if (current() && catalog.loaded && !catalog.failed) reconcile(catalog.snapshot)
    }
    val back = { if (current()) {
        if (selectedIds != null) { selectedIds = null; deletingSelected = null }
        else { visit.set(false); cancel(); onBack() }
    } }
    BackHandler(previewEnabled = backPreviewEnabled && selectedIds == null) { back() }
    val editorEnabled = enabled && resumed && request == null && !catalog.refreshing && !catalog.failed
    choosing?.let { selection ->
        DaiyuConfirmDialog("切换当前模型？", "使用 $pageTitle 的 ${selection.record.displayName} 作为当前会话模型。", "切换", false,
            onConfirm = {
                val choose = actions.choose
                if (choosing === selection && current() && selectedIds == null && request == null) {
                    choosing = null
                    if (choose == null || !currentEnabled || !actions.providerEnabled || !matches(selection)) {
                        notice = "目录或提供商状态已变化，请重新选择模型"
                    } else {
                        val token = AtomicBoolean(false)
                        request = token
                        // Consuming a ticket advances the revision even if binding later fails.
                        // Invalidate before dispatch so leaving this tab cannot retain stale tickets.
                        catalog.invalidate()
                        choose(selection, { token.get() || !visit.get() }) { success ->
                            if (current() && request === token && !token.get()) {
                                request = null
                                notice = if (success) "已切换至 ${selection.record.displayName}" else "未能切换，请确认会话空闲且配置有效后重试"
                                reload()
                            }
                        }
                    }
                }
            }, onDismiss = { if (choosing === selection) choosing = null })
    }
    val addVisit = adding
    if (addVisit != null) CatalogModelEditorDialog(CatalogModelEdit("", "自定义模型"), isNew = true,
        enabled = editorEnabled, canSave = !editorStale && editingEnabled, errorText = notice, saving = savingEditor,
        nativeSearchSupported = actions.nativeSearchSupported,
        onSave = { if (adding === addVisit) saveForm(it, null) }, onDismiss = { if (request == null && adding === addVisit) adding = null })
    editing?.let { selection ->
        val form = actions.form
        if (form != null) CatalogModelEditorDialog(form(selection.record), isNew = false,
            enabled = editorEnabled, canSave = !editorStale && editingEnabled, errorText = notice, saving = savingEditor,
        nativeSearchSupported = actions.nativeSearchSupported,
            canDelete = !editorStale,
            onDelete = { if (editing === selection && current() && currentEnabled && request == null && matches(selection)) { editing = null; deleting = selection.copy() } },
            onSave = { if (editing === selection) saveForm(it, selection) },
            onDismiss = { if (request == null && editing === selection) editing = null })
        else DaiyuTextInputDialog("编辑模型名称", selection.record.displayName, "仅更改显示名称，API模型ID保持不变", "保存",
            onConfirm = { name ->
                if (editing === selection && current() && matches(selection)) {
                    val value = name.trim()
                    if (value.isEmpty() || value.length > 200 || value.any { it.code < 0x20 || it.code == 0x7f })
                        notice = "请输入1至200字符的单行名称"
                    else submit(selection, value)
                }
            }, onDismiss = { if (editing === selection) editing = null })
    }
    deleting?.let { selection ->
        DaiyuConfirmDialog("删除这个本地模型？", "删除 ${selection.record.displayName} 的本地记录，不会删除远端模型；空闲会话立即清理，执行中的绑定在本次任务结束后清理。", "删除", true, deletionAppearance = true,
            onConfirm = { if (deleting === selection && current() && matches(selection)) submit(selection, null) },
            onDismiss = { if (deleting === selection) deleting = null })
    }
    deletingSelected?.let { selections ->
        DaiyuConfirmDialog("删除选中的 ${selections.size} 个本地模型？", "确定删除选中的 ${selections.size} 个本地模型？不会删除远端模型；空闲会话立即清理，执行中的绑定在本次任务结束后清理。", "删除", true,
            deletionAppearance = true, onConfirm = { submitSelected(selections) },
            onDismiss = { if (deletingSelected === selections) deletingSelected = null })
    }
    val selection = selectedIds
    val capturedSelectionLease = selectionLease
    fun selectionCurrent() = current() && capturedSelectionLease.isActive && selectionLease === capturedSelectionLease
    fun changeSelection(value: Set<String>) {
        if (selectionCurrent() && currentEnabled && request == null && selectedIds === selection) selectedIds = value
    }
    FloatingPageActionsLayout(Modifier.fillMaxSize().background(settingsPageBackground()), content = { bottomSpacerMinHeight ->
        SettingsScaffoldPage(pageTitle, onBack = back, modifier = Modifier.fillMaxSize(),
            actions = { if (selection == null) more() },
            bottomSpacerMinHeight = bottomSpacerMinHeight,
            // The short loading list must not clamp the retained model position to its first rows.
            listState = if (snapshot == null) loadingListState else listState,
            scrollBehavior = if (snapshot == null) loadingScrollBehavior else scrollBehavior) {
            headerContent()
            val visibleModels = snapshot?.models.orEmpty().filter {
                query.isBlank() || it.id.contains(query.trim(), true) || it.displayName.contains(query.trim(), true)
            }
            item("catalog-state") {
                val add = if (actions.add != null && editorEnabled && editingEnabled && selection == null && loaded && snapshot != null)
                    ({ notice = null; editorStale = false; addingBase = snapshot; adding = Any() }) else null
                if (selection == null) {
                    if (managementEndpoint != null) {
                        ProviderModelManagementCard(fetchingModels, onFetchModels.takeIf { editorEnabled }, add)
                    } else if (actions.add != null) {
                        ModelManagementAction("手动添加", DaiyuIcons.Add, "local-model-add", true,
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), add)
                    }
                }
                notice?.let { SettingsNote(it) }
                if (notice == null && catalog.failed) SettingsNote("模型列表读取失败，请重试")
                if (loaded && (snapshot == null || catalog.failed)) TextButton("重试", enabled = request == null,
                    onClick = { notice = null; reload() }, modifier = Modifier.testTag("local-model-refresh"))
                val ready = loaded && !catalog.failed
                val count = snapshot?.models?.size ?: 0
                if (count > 0 || query.isNotEmpty()) Box(Modifier.padding(top = 8.dp)) {
                    ProviderSearch(query, { query = it }, "搜索模型名称或 ID", "local-model-search")
                }
                val titleStyle = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium)
                val titleColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
                val accent = conversationAgentColors().onSoft
                if (selection == null) {
                    Row(Modifier.fillMaxWidth().padding(end = 22.dp), verticalAlignment = Alignment.Bottom) {
                        Column(Modifier.weight(1f)) {
                            SettingsSectionTitle(if (loaded && !catalog.failed) "本地模型 · $count" else "模型列表")
                        }
                        if (ready && count > 0 && actions.deleteSelected != null) {
                            Text("管理", style = titleStyle, color = if (editorEnabled) accent else titleColor,
                                modifier = Modifier.testTag("local-model-manage")
                                    .clickable(enabled = editorEnabled, role = Role.Button) {
                                        if (editing == null && adding == null && deleting == null && deletingSelected == null) {
                                            changeSelection(emptySet())
                                        }
                                    }.sizeIn(minWidth = 48.dp, minHeight = 48.dp).wrapContentSize(Alignment.BottomEnd).padding(bottom = 9.dp))
                        }
                    }
                } else {
                    val visibleIds = visibleModels.map { it.id }.toSet()
                    val allSelected = visibleIds.isNotEmpty() && selection.containsAll(visibleIds)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                        .heightIn(min = 48.dp)) {
                        Text("已选择 ${selection.size} 个", style = titleStyle,
                            color = titleColor, modifier = Modifier.weight(1f).alignByBaseline()
                                .testTag("local-model-count-title").padding(vertical = 8.dp))
                        Text(if (allSelected) "取消全选" else "全选", style = titleStyle,
                            color = accent.copy(alpha = if (editorEnabled && visibleIds.isNotEmpty()) 1f else .38f),
                            modifier = Modifier.alignByBaseline().testTag("local-model-select-all")
                                .clickable(enabled = editorEnabled && visibleIds.isNotEmpty(), role = Role.Button,
                                    onClick = { changeSelection(if (allSelected) selection - visibleIds else selection + visibleIds) })
                                .padding(vertical = 8.dp))
                        Text("反选", style = titleStyle,
                            color = accent.copy(alpha = if (editorEnabled && visibleIds.isNotEmpty()) 1f else .38f),
                            modifier = Modifier.alignByBaseline().padding(start = 12.dp).testTag("local-model-invert-selection")
                                .clickable(enabled = editorEnabled && visibleIds.isNotEmpty(), role = Role.Button,
                                    onClick = { changeSelection((selection - visibleIds) + (visibleIds - selection)) })
                                .padding(vertical = 8.dp))
                    }
                }
                if (loaded && !catalog.failed && snapshot?.models.isNullOrEmpty()) ProviderModelEmptyState("还没有模型，请从远端拉取或添加自定义模型")
                else if (ready && visibleModels.isEmpty()) ProviderModelEmptyState("没有匹配的模型，请更换关键词", filtering = true)
            }
            visibleModels.forEachIndexed { index, model ->
                item("local-model:${model.id}") {
                    val ticket = selectionIndex[model.id]
                    ProviderGroupItem(first = index == 0, last = index == visibleModels.lastIndex,
                        modifier = Modifier.testTag("local-model:${model.id}").semantics {
                            if (selection != null) {
                                role = Role.Checkbox
                                toggleableState = if (model.id in selection) ToggleableState.On else ToggleableState.Off
                            }
                        }.combinedClickable(enabled = editorEnabled && actions.deleteSelected != null,
                            onClick = {
                                if (selection != null) changeSelection(
                                    if (model.id in selection) selection - model.id else selection + model.id)
                                else if (actions.choose != null && selectionCurrent() && currentEnabled && selectedIds == null && request == null &&
                                    ticket != null && matches(ticket) && choosing == null && editing == null && adding == null) {
                                    when {
                                        !actions.providerEnabled -> notice = "请先启用提供商并保存配置"
                                        model.id == actions.currentModelId -> {
                                            notice = null; editorStale = false; editing = ticket.copy()
                                        }
                                        else -> choosing = ticket.copy()
                                    }
                                }
                            },
                            onLongClickLabel = "选择模型", onLongClick = {
                                if (selectionCurrent() && currentEnabled && request == null && selectedIds == null && editing == null && adding == null && deleting == null && deletingSelected == null && ticket != null && matches(ticket)) {
                                    notice = null; selectedIds = setOf(model.id)
                                }
                            })) {
                        val form = actions.form?.invoke(model)
                        val selected = model.id == actions.currentModelId
                        val palette = conversationAgentColors()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (actions.choose == null) {
                                Column(Modifier.weight(1f)) {
                                    Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp)
                                        .testTag("local-model-text:${model.id}")) {
                                        Text(model.displayName, fontWeight = FontWeight.Medium, fontSize = 16.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(model.id, fontSize = 12.sp, lineHeight = 18.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                    }
                                    FlowRow(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        val context = form?.contextWindow?.toIntOrNull()
                                        val labels = listOfNotNull(
                                            modelContextWindowLabel(context),
                                            "支持视觉".takeIf { form?.vision == true },
                                            (if (form?.preferNativeSearch == true && actions.nativeSearchSupported(model.id)) "原生搜索" else "搜索工具").takeIf { form?.searchTools == true })
                                        labels.forEach { label ->
                                            Text(label, style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                                color = MiuixTheme.colorScheme.onPrimary,
                                                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                                    .background(MiuixTheme.colorScheme.primary).padding(horizontal = 7.dp, vertical = 2.dp))
                                        }
                                    }
                                }
                            } else {
                                Column(Modifier.weight(1f).padding(start = 16.dp, end = 8.dp, top = 13.dp, bottom = 13.dp)
                                    .testTag("local-model-text:${model.id}")) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(model.displayName, modifier = Modifier.weight(1f, fill = false),
                                            fontWeight = FontWeight.Medium, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (selected) CurrentBadge()
                                    }
                                    Text(model.id, fontSize = 12.sp, lineHeight = 18.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                }
                                val context = form?.contextWindow?.toIntOrNull()
                                Text(modelContextWindowLabel(context).removeSuffix(" 上下文"), fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            }
                            Row(Modifier.padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (selection != null) {
                                    val checked = model.id in selection
                                    val colors = MiuixTheme.colorScheme
                                    Box(Modifier.padding(horizontal = 12.dp).size(24.dp).clip(CircleShape)
                                        .background(if (checked) DaiyuPalette.selectionAccent else colors.surfaceVariant)
                                        .testTag("local-model-selection:${model.id}"), contentAlignment = Alignment.Center) {
                                        if (checked) DaiyuIcon(DaiyuIcons.Check, null, tint = colors.onPrimary, size = 18.dp)
                                    }
                                } else {
                                    if (selected && actions.choose == null) DaiyuIcon(DaiyuIcons.Check, "当前模型", tint = DaiyuPalette.selectionAccent)
                                    Box(Modifier.size(48.dp).clip(CircleShape).testTag("local-model-rename:${model.id}")
                                        .clickable(enabled = editorEnabled) {
                                            if (current() && currentEnabled && selectedIds == null && request == null && ticket != null && matches(ticket)) {
                                                notice = null; editorStale = false; editing = ticket.copy()
                                            }
                                        }, contentAlignment = Alignment.Center) {
                                        DaiyuIcon(Icons.Rounded.Tune, "模型设置", size = 20.dp, tint = palette.onSoft,
                                            modifier = Modifier.background(palette.soft, CircleShape).padding(8.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (selection == null && actions.choose != null && visibleModels.isNotEmpty()) item("model-hint") {
                SettingsNote("点按名称可切换模型，点右侧按钮编辑能力和上下文窗口。")
            }
        }
    }) {
        if (selection != null) WidePageContent(fillHeight = false) { sidePadding ->
            Row(Modifier.fillMaxWidth().horizontalCutoutPadding().padding(horizontal = sidePadding)
                .navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("local-model-selection-actions"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val accents = resolveAppearanceActions(LocalAppearanceDark.current)
                val cancelSelection = { if (selectionCurrent() && selectedIds === selection) { selectedIds = null; deletingSelected = null } }
                val deleteSelection = {
                    if (selectionCurrent() && currentEnabled && request == null && selectedIds === selection) {
                        val tickets = selection.mapNotNull(selectionIndex::get)
                        if (tickets.size == selection.size && tickets.all(::matches)) deletingSelected = tickets
                    }
                }
                TextButton(text = "取消", enabled = editorEnabled,
                    onClick = cancelSelection,
                    colors = ButtonDefaults.textButtonColors(color = accents.secondaryContainer.compositeOver(settingsPageBackground()), textColor = accents.onSecondary),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("local-model-cancel-selection")
                        .semantics { this[RetainedListSelectionAction] = cancelSelection })
                TextButton(text = "删除", enabled = editorEnabled && selection.isNotEmpty(),
                    onClick = deleteSelection, colors = deletionButtonColors(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("local-model-delete-selected")
                        .semantics { this[RetainedListSelectionAction] = deleteSelection })
            }
        }
    }
}
