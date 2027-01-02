package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.ChatApplication
import app.daiyu.android.storage.ProviderRegistry
import app.daiyu.android.ui.components.StVisibleGroup
import app.daiyu.android.ui.components.pickerPaintProbe
import app.daiyu.android.ui.screens.settings.settingsDisclosureRotation
import app.daiyu.android.ui.components.GroupedPickerSearch
import app.daiyu.android.ui.components.GroupedPickerEmptyState
import app.daiyu.android.ui.components.pickerGroupSurface
import app.daiyu.android.ui.components.rememberSheetPastRise

import androidx.compose.foundation.background
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.haptics.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.daiyu.android.balance.BalanceState
import app.daiyu.android.balance.ui.ProviderBalanceAmount
import app.daiyu.android.balance.ui.ProviderBalanceIndicator
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.stapi.StPickerAccounts
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.settings.ModelCatalogEntryUi
import app.daiyu.android.voice.providers.SpeechModelCapabilities
import kotlinx.coroutines.flow.StateFlow
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.roundToInt

internal data class ChatModelProviderUi(
    val id: String,
    val name: String,
    val models: List<ModelCatalogEntryUi>,
    val balance: BalanceState? = null,
    val stAccount: StateFlow<StAccountInfo?>? = null,
)

internal data class ChatModelPickerState(
    val current: String,
    val models: List<ModelCatalogEntryUi>,
    val loading: Boolean = false,
    val message: String? = null,
    val enabled: Boolean = true,
    val providerId: String = "current",
    val providers: List<ChatModelProviderUi> = emptyList(),
    val switching: Boolean = false,
    val includeSpeech: Boolean = false,
) {
    fun visibleProviders(): List<ChatModelProviderUi> = providers.ifEmpty {
        listOf(ChatModelProviderUi(providerId, "当前供应商", models))
    }.mapNotNull { provider ->
        val visible = if (includeSpeech) provider.models else provider.models.filterNot {
            SpeechModelCapabilities.speechOnly(it.apiModelId)
        }
        if (visible.isEmpty()) null else provider.copy(models = visible)
    }
}

internal fun List<ChatModelProviderUi>.matchingModels(search: String): List<ChatModelProviderUi> {
    if (search.isEmpty()) return this
    return mapNotNull { provider ->
        if (provider.name.contains(search, true)) return@mapNotNull provider
        val models = provider.models.filter {
            it.apiModelId.contains(search, true) || it.displayName.contains(search, true)
        }
        if (models.isEmpty()) null else provider.copy(models = models)
    }
}

/** Optional selection controls for catalogs with provider-qualified row IDs. */
internal data class ChatModelPickerSelection(
    val excludedIds: Set<String>,
    val checkedIds: Set<String>,
    val onAdd: (() -> Unit)?,
)

@Composable
internal fun ChatModelPicker(
    state: ChatModelPickerState,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onSelectOtherProvider: (String, String) -> Unit = { _, _ -> },
    title: String = "选择模型",
    modifier: Modifier = Modifier,
    showStatusMessages: Boolean = true,
    onClearSelection: (() -> Unit)? = null,
) {
    ChatModelPicker(state, onSelect, onDismiss, onSelectOtherProvider, title, modifier,
        showStatusMessages, selection = null, onClearSelection = onClearSelection)
}

@Composable
internal fun ChatModelPicker(
    state: ChatModelPickerState,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onSelectOtherProvider: (String, String) -> Unit,
    title: String,
    modifier: Modifier,
    showStatusMessages: Boolean,
    selection: ChatModelPickerSelection?,
    onClearSelection: (() -> Unit)? = null,
) {
    ChatSelectionSheet(height = if (selection?.onAdd != null) 560.dp else 500.dp,
        title = title, showCloseButton = false, onDismiss = onDismiss,
        footer = {
            if (selection?.onAdd != null) AddModelsButton(selection.checkedIds.size, selection.onAdd)
        },
        automaticPopup = app.daiyu.android.diagnostics.PopupPerformanceCapture.Type.MODEL_PICKER) {
        // Read the catalog immediately, but keep the first empty loading view while the sheet
        // travels. Never replace a populated picker on a subsequent reload or during exit.
        val initialLoading = remember {
            state.takeIf { it.loading && it.providers.isEmpty() && it.models.isEmpty() && onClearSelection == null }
        }
        val displayed = if (initialLoading != null && !rememberSheetPastRise()) initialLoading else state
        ChatModelPickerContent(displayed, onSelect, onSelectOtherProvider, modifier, showStatusMessages, onClearSelection, selection)
    }
}

@Composable
private fun AddModelsButton(count: Int, onAdd: () -> Unit) {
    val colors = usagePalette()
    val enabled = count > 0
    Box(Modifier.fillMaxWidth().padding(top = 12.dp).height(48.dp).clip(RoundedCornerShape(15.dp))
        .background(if (enabled) colors.accent else colors.line)
        .clickable(enabled = enabled, role = Role.Button, onClick = onAdd),
        contentAlignment = Alignment.Center) {
        Text(if (enabled) "添加（$count）" else "添加", color = if (enabled) colors.onPrimary else colors.muted,
            fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ChatModelPickerContent(
    state: ChatModelPickerState,
    onSelect: (String) -> Unit,
    onSelectOtherProvider: (String, String) -> Unit,
    modifier: Modifier,
    showStatusMessages: Boolean,
    onClearSelection: (() -> Unit)?,
    selection: ChatModelPickerSelection?,
) {
    val multiple = selection?.onAdd != null
    var query by remember { mutableStateOf("") }
    var searchCollapsed by remember(query) { mutableStateOf(emptySet<String>()) }
    // Only user toggles animate. Keep the clock outside lazy items so scrolling or
    // bottom backfill cannot restart it. A reversal reuses the current fraction.
    val motions = remember(query, state.providerId) {
        mutableStateMapOf<String, PickerGroupMotion>()
    }
    val colors = usagePalette()
    val selectedBackground = colors.selectionContainer
    val search = query.trim()
    val listState = rememberLazyListState()
    LaunchedEffect(search) {
        if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
            listState.scrollToItem(0)
        }
    }
    val providers = remember(state.providers, state.models, state.providerId, state.includeSpeech) {
        state.visibleProviders()
    }
    val initialProvider = if (selection != null && state.providerId.isEmpty()) providers.firstOrNull()?.id else state.providerId
    var expanded by remember(initialProvider) { mutableStateOf(initialProvider) }
    if (selection != null && !multiple && state.current.isNotEmpty()) {
        LaunchedEffect(state.providerId, state.current) {
            // At entry each preceding (collapsed) provider contributes a heading and a gap.
            val group = providers.indexOfFirst { it.id == state.providerId }
            val row = providers.getOrNull(group)?.models?.indexOfFirst { it.id == state.current } ?: -1
            if (search.isEmpty() && row >= 0) listState.scrollToItem(group * 2 + 1 + row)
        }
    }
    val groups = remember(providers, search) { providers.matchingModels(search) }
    fun isOpen(id: String) = if (search.isNotEmpty()) id !in searchCollapsed else expanded == id
    fun toggle(id: String) {
        val open = isOpen(id)
        motions.getOrPut(id) { PickerGroupMotion(open) }
        if (search.isNotEmpty()) {
            searchCollapsed = if (open) searchCollapsed + id else searchCollapsed - id
        } else {
            expanded?.takeIf { it != id }?.let { previous ->
                // When switching to a later provider, it is the tail of the old
                // group that is still on screen. Preserve those keys as anchors.
                motions.getOrPut(previous) {
                    PickerGroupMotion(true, fromEnd = groups.indexOfFirst { it.id == previous } <
                        groups.indexOfFirst { it.id == id })
                }
            }
            expanded = if (open) null else id
        }
    }
    motions.forEach { (id, motion) ->
        key(id) {
            val open = isOpen(id)
            LaunchedEffect(motion, open) {
                motion.fraction.animateTo(if (open) 1f else 0f, tween(220))
                motions.remove(id)
            }
        }
    }
    val canSelect = state.enabled && !state.loading && !state.switching
    val visuallyEnabled = (state.enabled || state.switching) && !state.loading
    val status = when {
        state.loading -> null // Keep loading in accessibility semantics only during entry and refresh.
        state.message != null -> state.message
        !state.enabled && !state.switching -> "当前任务结束后可切换模型"
        else -> null
    }
    val hasListContent = groups.isNotEmpty() || (onClearSelection != null && search.isEmpty())
    val emptyMessage = when {
        hasListContent -> null
        showStatusMessages && status != null -> status
        !state.loading && search.isNotEmpty() -> "没有找到匹配的模型"
        showStatusMessages && !state.loading && !state.includeSpeech -> "暂无可选模型"
        else -> null
    }
    Box(modifier.fillMaxSize()) {
        Column(Modifier.testTag("chat-model-picker").semantics {
            stateDescription = if (state.loading) "正在读取模型目录" else "模型目录读取完成"
        }.fillMaxSize()) {
            GroupedPickerSearch(query, { query = it }, "搜索模型 / 供应商", "搜索模型或供应商",
                Modifier.testTag("chat-model-search"))
            Spacer(Modifier.height(16.dp))
            if (showStatusMessages && status != null && hasListContent) Text(status, color = colors.muted, fontSize = 13.sp, lineHeight = 20.sp,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp))
            Box(Modifier.fillMaxWidth().weight(1f).testTag("chat-model-content")
                .pickerPaintProbe(assistant = false, ready = !state.loading, populated = hasListContent)) {
                if (!state.loading || hasListContent) LazyColumn(Modifier.testTag("chat-model-list").fillMaxSize().padding(end = 2.dp),
                    state = listState) {
                    if (onClearSelection != null && search.isEmpty()) item(key = "clear-selection") {
                        Row(Modifier.testTag("chat-model-clear").fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = canSelect, role = Role.Button,
                                interactionSource = remember { MutableInteractionSource() }, indication = null,
                                onClick = onClearSelection).padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text("无", color = colors.muted, fontSize = 14.sp, lineHeight = 22.sp)
                        }
                    }
                    groups.forEach { provider ->
                        val open = isOpen(provider.id)
                        val motion = motions[provider.id]
                        val showRows = open || motion != null
                        val surface = Color.White.copy(alpha = if (colors.dark) .012f else .14f)
                        item(key = "heading:${provider.id}") {
                            Row(Modifier.testTag("chat-model-provider:${provider.id}").fillMaxWidth()
                                .pickerGroupSurface(top = true, bottom = !showRows, surface = surface, line = colors.line)
                                .clickable(role = Role.Button, interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    toggle(provider.id)
                                }
                                .semantics { heading(); stateDescription = if (open) "已展开" else "已折叠" }
                                .heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                val st = provider.stAccount?.let { flow ->
                                    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as? ChatApplication
                                    if (app != null && ProviderRegistry.validSlotId(provider.id)) {
                                        StVisibleGroup(listState, "heading:${provider.id}", flow) {
                                            StPickerAccounts.followVisibleGroup(app.controller.providers, provider.id, flow)
                                        }
                                    }
                                    key(flow) { flow.collectAsStateWithLifecycle().value }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(provider.name, color = colors.toolbar, fontSize = 14.sp, lineHeight = 20.sp,
                                        fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("chat-model-provider-name:${provider.id}"))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${provider.models.size} 个模型", color = colors.muted, fontSize = 12.sp,
                                            lineHeight = 18.sp, maxLines = 1,
                                            modifier = Modifier.alignByBaseline().testTag("chat-model-count:${provider.id}"))
                                        if (st != null) {
                                            Text(" · ${st.group}", color = colors.muted, fontSize = 12.sp, lineHeight = 18.sp,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false).alignByBaseline().testTag("st-group:${provider.id}"))
                                            Text(" · ${st.ratio}", color = colors.muted, fontSize = 12.sp, lineHeight = 18.sp,
                                                maxLines = 1, modifier = Modifier.alignByBaseline().testTag("st-ratio:${provider.id}"))
                                        }
                                    }
                                }
                                if (provider.stAccount != null) {
                                    val context = androidx.compose.ui.platform.LocalContext.current
                                    val amount = StPickerAccounts.amount(st, modelPickerProviderBalance(provider))
                                    if (amount != null && StPickerAccounts.showBalance(context, provider.id)) {
                                        ProviderBalanceAmount(amount.removePrefix("¥"),
                                            modifier = Modifier.testTag("chat-model-provider-balance:${provider.id}"),
                                            textStyle = TextStyle(fontSize = 12.sp, lineHeight = 18.sp))
                                    }
                                } else modelPickerProviderBalance(provider)?.let { balance ->
                                    ProviderBalanceIndicator(state = balance,
                                        modifier = Modifier.testTag("chat-model-provider-balance:${provider.id}"),
                                        textStyle = TextStyle(fontSize = 12.sp, lineHeight = 18.sp))
                                }
                                Icon(DaiyuIcons.ChevronRight, null, Modifier.testTag("chat-model-provider-expand:${provider.id}").size(18.dp).settingsDisclosureRotation(open), tint = colors.muted)
                            }
                        }
                        // A 500dp sheet fits fewer than ten 56dp rows. Never let
                        // zero-height animation frames compose the whole catalog.
                        val rows = when {
                            motion == null -> provider.models
                            motion.fromEnd -> provider.models.takeLast(10)
                            else -> provider.models.take(10)
                        }
                        if (showRows) itemsIndexed(rows, key = { _, model -> "model:${provider.id}:${model.id}" }) { index, model ->
                            val excluded = selection != null && model.id in selection.excludedIds
                            val selected = if (multiple) selection?.checkedIds?.contains(model.id) == true
                                else provider.id == state.providerId && model.id == state.current
                            val canSelectRow = canSelect && open && !excluded
                            val interaction = remember { MutableInteractionSource() }
                            val select = {
                                if (provider.id == state.providerId) onSelect(model.id)
                                else onSelectOtherProvider(provider.id, model.id)
                            }
                            val tag = if (provider.id == state.providerId) "chat-model-option:${model.id}"
                                else "chat-model-option:${provider.id}:${model.id}"
                            Box(Modifier.fillMaxWidth()
                                .then(if (open) Modifier else Modifier.clearAndSetSemantics {})
                                .pickerGroupSurface(top = false, bottom = index == rows.lastIndex, surface = surface, line = colors.line)
                                .pickerRowExtent(motion)
                                .padding(start = 4.dp, end = 4.dp, bottom = if (index == rows.lastIndex) 4.dp else 2.dp)) {
                                Row(Modifier.testTag(tag).fillMaxWidth().alpha(if (visuallyEnabled) 1f else .45f)
                                    .clip(RoundedCornerShape(12.dp)).background(when { selected -> selectedBackground; colors.dark -> colors.background; else -> Color.Transparent })
                                    .then(if (multiple) Modifier.toggleable(value = selected, enabled = canSelectRow,
                                        role = Role.Checkbox, interactionSource = interaction, indication = null) { select() }
                                    else Modifier.selectable(selected = selected, enabled = canSelectRow, role = Role.RadioButton,
                                        interactionSource = interaction, indication = null, onClick = select))
                                    .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ModelBrandIcon(model.apiModelId, Modifier.size(22.dp).testTag("chat-model-brand:${provider.id}:${model.id}")
                                        .then(if (excluded) Modifier.alpha(.6f) else Modifier),
                                        displayName = model.displayName, tint = colors.accent, providerName = provider.name)
                                    Column(Modifier.weight(1f).modelNameOpticalAlignment()) {
                                        Text(model.displayName, color = when { excluded -> colors.muted; selected -> colors.selectionContent; else -> colors.text },
                                            fontSize = 16.sp, lineHeight = 24.sp,
                                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                            modifier = Modifier.testTag("chat-model-name:${provider.id}:${model.id}"))
                                        if (model.displayName != model.apiModelId) Text(model.apiModelId,
                                            color = if (selection != null && selected) colors.selectionContent else colors.muted,
                                            fontSize = 12.sp, lineHeight = 18.sp,
                                            modifier = Modifier.padding(top = 3.dp).testTag("chat-model-id:${provider.id}:${model.id}"))
                                    }
                                    if (excluded) {
                                        Text("已添加", color = colors.muted, fontSize = 12.sp, lineHeight = 18.sp)
                                    } else Box(Modifier.size(22.dp).testTag("chat-model-indicator:${provider.id}:${model.id}").clip(CircleShape)
                                        .background(if (selected) colors.accent else Color.Transparent), contentAlignment = Alignment.Center) {
                                        if (selected) Icon(DaiyuIcons.Check, if (multiple) null else "当前模型", Modifier.size(14.dp),
                                            tint = if (selection != null) Color.White else colors.onPrimary)
                                    }
                                }
                            }
                        }
                        item(key = "gap:${provider.id}") {
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }
                emptyMessage?.let {
                    GroupedPickerEmptyState(it, Modifier.matchParentSize().testTag("chat-model-empty"),
                        fontSize = if (showStatusMessages && status != null) 13.sp else 14.sp,
                        lineHeight = if (showStatusMessages && status != null) 20.sp else 22.sp)
                }
            }
        }
    }
}

private class PickerGroupMotion(open: Boolean, val fromEnd: Boolean = false) {
    val fraction = Animatable(if (open) 1f else 0f)
}

// Change the measured height, not placement offsets: LazyColumn can then fill
// from above at the scroll limit without moving headers through one another.
private fun Modifier.pickerRowExtent(motion: PickerGroupMotion?): Modifier {
    if (motion == null) return this
    return graphicsLayer { clip = true; alpha = motion.fraction.value }.layout { measurable, constraints ->
        val row = measurable.measure(constraints)
        val height = (row.height * motion.fraction.value).roundToInt()
        layout(row.width, height) { row.placeRelative(0, (height - row.height) / 2) }
    }
}
