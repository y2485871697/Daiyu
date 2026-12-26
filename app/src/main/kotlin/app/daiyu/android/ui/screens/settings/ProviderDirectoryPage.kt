package app.daiyu.android.ui.screens.settings

import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalView
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.WindowFramePerformance
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.destructiveColors
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.RowScope
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.itemsIndexed
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.style.TextOverflow
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import app.daiyu.android.ui.haptics.miuix.TextButton
import app.daiyu.android.ui.layout.WidePageContent
import app.daiyu.android.ui.layout.horizontalCutoutPadding
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.components.OptionSelectionItem
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Modifier
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ProviderRegistrySnapshot
import app.daiyu.android.storage.RegisteredProvider
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text

internal data class ProviderCardSummary(val endpoint: String, val protocol: ProviderProtocol, val modelCount: Int?,
    val models: Map<String, String> = emptyMap(), val current: ProviderModelCaption? = null,
    private val preparedName: String? = null,
) {
    // Owned by this exact summary (including a negative match), never by slot id alone.
    private val preparedBrand = preparedName?.let { brandFor(it) }
    fun displayBrand(name: String): ProviderTemplate? = if (preparedName == name) preparedBrand else brandFor(name)

    fun description(enabled: Boolean): String = listOfNotNull(
        endpoint.takeIf { it.isNotBlank() },
        listOfNotNull(if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint)) "豆包语音" else when (protocol) {
            ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS -> "OpenAi"
            ProviderProtocol.MESSAGES -> "Anthropic"
            ProviderProtocol.GEMINI -> "Gemini"
            else -> null
        }, modelCount?.let { "$it 个模型" }, "禁用".takeUnless { enabled }).joinToString(" · ").takeIf { it.isNotEmpty() },
    ).joinToString("\n")
}

internal class ProviderDirectoryState {
    var filter by mutableIntStateOf(0)
    var order by mutableIntStateOf(0)
    var showTemplates by mutableStateOf(false)
    var library = ProviderLibraryState()
}

internal val RetainedListSelectionAction = SemanticsPropertyKey<() -> Unit>("RetainedListSelectionAction")

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ProviderDirectoryPage(
    registry: ProviderRegistrySnapshot?, summaries: Map<String, ProviderCardSummary>,
    query: String, onQuery: (String) -> Unit, enabled: Boolean, notice: String?,
    onBack: () -> Unit, onAddOpenAi: () -> Unit, onAddAnthropic: () -> Unit,
    onOpen: (RegisteredProvider) -> Unit, onSelect: (RegisteredProvider) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    onAddSpeech: () -> Unit = {},
    selectedSlots: Set<String>? = null,
    onSelectionChange: (Set<String>) -> Unit = {},
    onDeleteSelected: () -> Unit = {},
    onSetSelectedEnabled: (Boolean) -> Unit = {},
    onCancelSelection: () -> Unit = {},
    navigationEnabled: Boolean = enabled,
    currentProviderSlotId: String? = null,
    addEnabled: Boolean = enabled,
    onTemplate: (ProviderTemplate) -> Unit = {},
    onToggle: (RegisteredProvider) -> Unit = {},
    onManage: () -> Unit = {},
    directory: ProviderDirectoryState = remember { ProviderDirectoryState() },
) {
    // Fixed categories only. The directory is lazy: timing the route alone misses
    // the real first composition of the prefix and rows inside list measurement.
    val view = LocalView.current
    val timing = remember(view) { WindowFramePerformance.forContext(view.context) }
    // Separate the page shell from lazy first compositions. The flag distinguishes
    // a pending registry from a published one; never record search or model data.
    val directoryWork = timing?.navigationWork?.begin(NavigationStage.PROVIDER_DIRECTORY)
    val measureRow = remember(timing) {
        if (timing == null || !timing.recordingPageFrames()) Modifier else Modifier.layout { child, constraints ->
            val span = timing.navigationWork.begin(NavigationStage.PROVIDER_MEASURE)
            val row = child.measure(constraints)
            span?.finish()
            layout(row.width, row.height) { row.placeRelative(0, 0) }
        }
    }
    val filter = directory.filter
    val order = directory.order
    var sorting by remember { mutableStateOf(false) }
    val projection = timing?.navigationWork?.begin(NavigationStage.PROVIDER_PROJECTION)
    val providers = registry?.providers.orEmpty()
    val activeCount = remember(registry) { providers.count { it.enabled } }
    val current = remember(registry, currentProviderSlotId) {
        providers.firstOrNull { it.slotId == currentProviderSlotId && it.enabled }
    }
    val rows = remember(registry, summaries, query, filter, order) {
        val term = query.trim()
        if (term.isEmpty() && filter == 0 && order == 0) return@remember providers
        val filtered = providers.filter { registration ->
            val card = summaries[registration.slotId]
            (filter == 0 || registration.enabled == (filter == 1)) && (term.isEmpty() ||
                registration.name.contains(term, ignoreCase = true) || card?.endpoint?.contains(term, true) == true ||
                card?.models?.any { (id, name) -> id.contains(term, true) || name.contains(term, true) } == true)
        }
        when (order) {
            1 -> filtered.sortedBy { it.name.lowercase() }
            2 -> filtered.sortedByDescending { summaries[it.slotId]?.modelCount ?: -1 }
            3 -> filtered.reversed()
            else -> filtered
        }
    }
    projection?.finish(if (registry == null) 0 else 1)
    val empty = registry != null && rows.isEmpty()
    if (sorting) OptionSelectionSheet("排序方式", onDismiss = { sorting = false }) {
        listOf("默认顺序", "按名称排序", "按模型数量从多到少", "最近添加优先").forEachIndexed { index, name ->
            OptionSelectionItem(name, index == order) { directory.order = index; sorting = false }
        }
    }
    if (directory.showTemplates) ProviderLibrary(directory.library, { directory.showTemplates = false }) { item ->
        if (directory.showTemplates && addEnabled && selectedSlots == null) {
            directory.showTemplates = false
            when (item.id) {
                "openai" -> onAddOpenAi()
                "doubao" -> onAddSpeech()
                "claude" -> onAddAnthropic()
                else -> onTemplate(item)
            }
        }
    }
    val visibleIds = remember(rows) { rows.map { it.slotId }.toSet() }
    val canSelect = enabled && visibleIds.isNotEmpty()
    val dark = LocalAppearanceDark.current
    val accent = if (dark) MiuixTheme.colorScheme.primary else Color(0xff685480)
    val selectionBar: (@Composable () -> Unit)? = if (selectedSlots == null) null else {
        {
            val allSelected = visibleIds.isNotEmpty() && selectedSlots.containsAll(visibleIds)
            Row(Modifier.fillMaxWidth().background(settingsPageBackground()).statusBarsPadding()
                .horizontalCutoutPadding().heightIn(min = 56.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("取消", color = MiuixTheme.colorScheme.onSurface, fontSize = 15.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(min = 60.dp).testTag("provider-cancel-selection")
                        .semantics { this[RetainedListSelectionAction] = onCancelSelection }
                        .clickable(enabled = enabled, role = Role.Button, onClick = onCancelSelection).padding(vertical = 13.dp))
                Text("已选择 ${selectedSlots.size} 项", textAlign = TextAlign.Center, fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("provider-count-title"))
                Text(if (allSelected) "全不选" else "全选", fontSize = 15.sp, textAlign = TextAlign.Center,
                    color = if (canSelect) accent else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.widthIn(min = 60.dp).testTag("provider-select-all")
                        .clickable(enabled = canSelect, role = Role.Button) {
                            onSelectionChange(if (allSelected) selectedSlots - visibleIds else selectedSlots + visibleIds)
                        }.padding(vertical = 13.dp))
            }
        }
    }
    Column(modifier.fillMaxSize().background(settingsPageBackground())) {
        SettingsScaffoldPage("模型提供商", onBack, Modifier.weight(1f).fillMaxWidth(), listState = listState,
            alternateTopBar = selectionBar, centerLastContentItem = empty, actions = {
                if (selectedSlots == null) {
                    IconButton(onClick = { directory.library = ProviderLibraryState(); directory.showTemplates = true }, enabled = addEnabled,
                        modifier = Modifier.size(48.dp).testTag("provider-library-add")) {
                        Box(Modifier.size(38.dp).background(settingsCardColor(), CircleShape),
                            contentAlignment = Alignment.Center) {
                            DaiyuIcon(DaiyuIcons.Add, "添加提供商", tint = accent, size = 23.dp)
                        }
                    }
                }
            }) {
            item("provider-hero") {
                val itemWork = timing?.navigationWork?.begin(NavigationStage.PROVIDER_HERO)
                androidx.compose.animation.AnimatedVisibility(visible = selectedSlots == null,
                    enter = expandVertically(tween(200)), exit = shrinkVertically(tween(180))) {
                    val card = current?.let { summaries[it.slotId] }
                    val brand = remember(current, card) {
                        current?.let { card?.displayBrand(it.name) }
                    }
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        ProviderHero(brand, current?.name.orEmpty(), card?.current)
                    }
                }
                itemWork?.finish(if (registry == null) 0 else 1)
            }
            item("provider-search") {
                val itemWork = timing?.navigationWork?.begin(NavigationStage.PROVIDER_SEARCH)
                Box(Modifier.padding(top = 9.dp, bottom = 3.dp)) {
                    ProviderSearch(query, onQuery, "搜索提供商或模型", "provider-search", sort = { sorting = true }, sorted = order != 0)
                }
                itemWork?.finish()
            }
            notice?.let { item("provider-notice") { SettingsNote(it, error = true) } }
            item("provider-filter") {
                val itemWork = timing?.navigationWork?.begin(NavigationStage.PROVIDER_FILTER)
                Row(Modifier.fillMaxWidth().testTag("provider-filters").padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        ProviderChips(listOf("全部 ${providers.size}", "已启用 $activeCount", "已停用 ${providers.size - activeCount}"), filter) { directory.filter = it }
                    }
                    if (selectedSlots == null) {
                        Row(Modifier.testTag("provider-manage").clickable(enabled = canSelect, role = Role.Button,
                            onClick = onManage).padding(horizontal = 5.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            DaiyuIcon(DaiyuIcons.Edit, null, tint = accent, size = 16.dp)
                            Text("管理", color = accent, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                    } else {
                        Text("反选", color = if (canSelect) accent else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            fontSize = 13.sp, modifier = Modifier.testTag("provider-invert-selection")
                                .clickable(enabled = canSelect, role = Role.Button) {
                                    onSelectionChange((selectedSlots - visibleIds) + (visibleIds - selectedSlots))
                                }.padding(horizontal = 10.dp, vertical = 12.dp))
                    }
                }
                itemWork?.finish()
            }
            if (empty) item("provider-no-results") {
                Box(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                    Text(if (providers.isEmpty()) "还没有提供商" else "没有匹配的提供商",
                        modifier = Modifier.testTag("provider-empty-message"), textAlign = TextAlign.Center,
                        style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
            itemsIndexed(rows, key = { _, registration -> registration.slotId }) { index, registration ->
                val itemWork = timing?.navigationWork?.begin(NavigationStage.PROVIDER_ROW)
                val info = summaries[registration.slotId]
                val brand = remember(registration.name, info) { info?.displayBrand(registration.name) }
                ProviderGroupItem(first = index == 0, last = index == rows.lastIndex, modifier = measureRow) {
                    val checked = registration.slotId in selectedSlots.orEmpty()
                    val highlight = if (dark) DaiyuPalette.selectionAccent.copy(alpha = .20f) else Color(0xfff0ecf7)
                    Row(Modifier.fillMaxWidth().background(if (checked) highlight else Color.Transparent)
                        .testTag("provider-open-${registration.slotId}").semantics {
                            if (selectedSlots != null) {
                                role = Role.Checkbox
                                toggleableState = if (registration.slotId in selectedSlots) ToggleableState.On else ToggleableState.Off
                            }
                        }.combinedClickable(enabled = if (selectedSlots == null) navigationEnabled else enabled,
                            onClick = {
                                if (selectedSlots == null) onOpen(registration)
                                else onSelectionChange(if (registration.slotId in selectedSlots) selectedSlots - registration.slotId
                                    else selectedSlots + registration.slotId)
                            }, onLongClickLabel = "选择提供商",
                            onLongClick = { if (enabled && selectedSlots == null) onSelect(registration) }).heightIn(min = 74.dp).padding(start = 16.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        ProviderMark(brand, 44.dp)
                        Column(Modifier.weight(1f).padding(start = 12.dp, end = 5.dp).modelNameOpticalAlignment()) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(registration.name, modifier = Modifier.weight(1f, fill = false), fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (currentProviderSlotId == registration.slotId) {
                                    CurrentBadge(Modifier.testTag("provider-current-${registration.slotId}")
                                        .semantics { contentDescription = "当前提供商" })
                                }
                            }
                            info?.let { card ->
                                val format = when {
                                    app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(card.endpoint) -> "豆包语音"
                                    card.protocol == ProviderProtocol.RESPONSES -> "Responses API"
                                    card.protocol == ProviderProtocol.CHAT_COMPLETIONS -> "Chat Completions"
                                    card.protocol == ProviderProtocol.MESSAGES -> "Messages API"
                                    card.protocol == ProviderProtocol.GEMINI -> "Gemini API"
                                    else -> "未知协议"
                                }
                                val status = "已停用".takeIf { selectedSlots != null && !registration.enabled }
                                Text(listOfNotNull(status, format, card.modelCount?.let { "$it 个模型" }).joinToString(" · "),
                                    fontSize = 13.sp, lineHeight = 19.sp, color = if (dark) MiuixTheme.colorScheme.onSurfaceVariantSummary else Color(0xff70717e),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (selectedSlots != null) {
                            val ring = if (dark) Color(0xffb5b2bf) else Color(0xff989aa7)
                            val fill = if (dark) MiuixTheme.colorScheme.primary else Color(0xff806895)
                            Box(Modifier.padding(horizontal = 7.dp).size(22.dp).clip(CircleShape)
                                .border(1.8.dp, if (checked) fill else ring, CircleShape)
                                .background(if (checked) fill else Color.Transparent)
                                .testTag("provider-selection-${registration.slotId}"), contentAlignment = Alignment.Center) {
                                if (checked) DaiyuIcon(DaiyuIcons.Check, null, tint = MiuixTheme.colorScheme.onPrimary, size = 16.dp)
                            }
                        } else {
                            // The glyph and the 48dp switch target already contribute ~10dp of visible space.
                            DaiyuIcon(DaiyuIcons.ChevronRight, null,
                                modifier = Modifier.padding(end = 2.dp).testTag("provider-chevron-${registration.slotId}"),
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .65f), size = 16.dp)
                            SettingsSwitch(registration.enabled, { onToggle(registration) },
                                modifier = Modifier.testTag("provider-toggle-${registration.slotId}")
                                    .semantics { contentDescription = "启用 ${registration.name}" }, enabled = enabled, colors = settingsRowSwitchColors())
                        }
                    }
                }
                itemWork?.finish()
            }
        }
        if (selectedSlots != null) WidePageContent(fillHeight = false) { sidePadding ->
            val selectedProviders = providers.filter { it.slotId in selectedSlots }
            Row(Modifier.fillMaxWidth().horizontalCutoutPadding().padding(horizontal = sidePadding)
                .background(settingsCardColor(), RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .navigationBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp)
                .testTag("provider-selection-actions")) {
                DirectoryAction("启用", DaiyuIcons.Check, "provider-enable-selected", accent,
                    enabled && selectedProviders.any { !it.enabled }) { onSetSelectedEnabled(true) }
                DirectoryAction("停用", DaiyuIcons.Pause, "provider-disable-selected", accent,
                    enabled && selectedProviders.any { it.enabled }) { onSetSelectedEnabled(false) }
                DirectoryAction("删除", DaiyuIcons.Delete, "provider-delete-selected",
                    if (dark) Color(0xffff99a3) else destructiveColors().container,
                    enabled && selectedSlots.isNotEmpty(), onDeleteSelected)
            }
        }
    }
    directoryWork?.finish(if (registry == null) 0 else 1)
}

@Composable
private fun RowScope.DirectoryAction(label: String, icon: ImageVector, tag: String, tint: Color,
    enabled: Boolean, onClick: () -> Unit) {
    val color = if (enabled) tint else if (LocalAppearanceDark.current) Color(0xff9996a2) else Color(0xff878894)
    Column(Modifier.weight(1f).heightIn(min = 60.dp).testTag(tag)
        .semantics { this[RetainedListSelectionAction] = onClick }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        DaiyuIcon(icon, null, tint = color, size = 22.dp)
        Text(label, fontSize = 13.sp, color = color, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun ProviderAuthenticationPage(enabled: Boolean, notice: String?, onBack: () -> Unit, onApiKey: () -> Unit, onOAuth: () -> Unit = {}) {
    ChatSelectionSheet("选择认证方式", onBack, showCloseButton = false) {
        notice?.let { SettingsNote(it, error = true) }
        SettingsRow("API Key", summary = "OpenAI 官方接口或兼容的第三方站点",
            tag = "provider-auth-api-key", leading = { ProviderOptionIcon(DaiyuIcons.Key) },
            showChevron = true, onClick = if (enabled) onApiKey else null)
        SettingsRow("OAuth", summary = "使用 OpenAI Codex 登录", tag = "provider-auth-oauth",
            leading = { ProviderOptionIcon(DaiyuIcons.Model) }, showChevron = true, onClick = if (enabled) onOAuth else null)
        TextButton("返回提供商类型", onClick = onBack, modifier = Modifier.fillMaxWidth())
    }
}
