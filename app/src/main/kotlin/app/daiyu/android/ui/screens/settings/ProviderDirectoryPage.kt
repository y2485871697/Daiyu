package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.components.deletionButtonColors
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import androidx.compose.foundation.ExperimentalFoundationApi
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import app.daiyu.android.ui.layout.FloatingPageActionsLayout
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
import androidx.compose.ui.graphics.compositeOver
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
) {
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
    var gallery by mutableStateOf(false)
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
    onCancelSelection: () -> Unit = {},
    navigationEnabled: Boolean = enabled,
    currentProviderSlotId: String? = null,
    addEnabled: Boolean = enabled,
    onTemplate: (ProviderTemplate) -> Unit = {},
    onToggle: (RegisteredProvider) -> Unit = {},
    onManage: () -> Unit = {},
    directory: ProviderDirectoryState = remember { ProviderDirectoryState() },
) {
    val filter = directory.filter
    val order = directory.order
    var sorting by remember { mutableStateOf(false) }
    val providers = registry?.providers.orEmpty()
    val activeCount = providers.count { it.enabled }
    val current = providers.firstOrNull { it.slotId == currentProviderSlotId && it.enabled }
    val rows = remember(registry, summaries, query, filter, order) {
        val term = query.trim()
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
    if (sorting) OptionSelectionSheet("排序方式", onDismiss = { sorting = false }) {
        listOf("默认顺序", "按名称排序", "按模型数量从多到少", "最近添加优先").forEachIndexed { index, name ->
            OptionSelectionItem(name, index == order) { directory.order = index; sorting = false }
        }
    }
    if (directory.gallery) {
        ProviderLibrary(true, { directory.gallery = false }) {}
        return
    }
    if (directory.showTemplates) ProviderLibrary(false, { directory.showTemplates = false }) { item ->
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
    FloatingPageActionsLayout(modifier.fillMaxSize().background(settingsPageBackground()), content = { bottomSpacerMinHeight ->
        SettingsScaffoldPage("模型提供商", onBack, Modifier.fillMaxSize(), listState = listState,
            bottomSpacerMinHeight = bottomSpacerMinHeight, actions = {
                if (selectedSlots == null) {
                    IconButton(onClick = { directory.gallery = true }, modifier = Modifier.testTag("provider-gallery")) {
                        DaiyuIcon(DaiyuIcons.Image, "预览品牌卡片", size = 21.dp)
                    }
                    IconButton(onClick = { directory.showTemplates = true }, enabled = addEnabled,
                        modifier = Modifier.testTag("provider-library-add")) {
                        Box(Modifier.size(34.dp).background(MiuixTheme.colorScheme.primary, CircleShape),
                            contentAlignment = Alignment.Center) {
                            DaiyuIcon(DaiyuIcons.Add, "添加提供商", tint = MiuixTheme.colorScheme.onPrimary, size = 22.dp)
                        }
                    }
                }
            }) {
            if (selectedSlots == null) item("provider-hero") {
                val card = current?.let { summaries[it.slotId] }
                val brand = remember(current, card) {
                    current?.let { card?.brandFor(it.name) }
                }
                Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    ProviderHero(brand, current?.name.orEmpty(), card?.current)
                }
            }
            item("provider-search") {
                Box(Modifier.padding(top = 9.dp, bottom = 3.dp)) {
                    ProviderSearch(query, onQuery, "搜索提供商或模型", "provider-search", sort = { sorting = true }, sorted = order != 0)
                }
            }
            if (!enabled && navigationEnabled && registry != null && selectedSlots == null && addEnabled) item("provider-locked") {
                SettingsNote("任务运行中，暂时不能更改启用状态或批量删除。仍可进入详情管理模型。")
            }
            notice?.let { item("provider-notice") { SettingsNote(it, error = true) } }
            if (selectedSlots == null) item("provider-filter") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        ProviderChips(listOf("全部 ${providers.size}", "已启用 $activeCount", "已停用 ${providers.size - activeCount}"), filter) { directory.filter = it }
                    }
                    Text("管理", color = MiuixTheme.colorScheme.primary, fontSize = 13.sp,
                        modifier = Modifier.testTag("provider-manage").clickable(enabled = enabled && providers.isNotEmpty(),
                            role = Role.Button, onClick = onManage).padding(horizontal = 8.dp, vertical = 12.dp))
                }
            }
            if (rows.isEmpty() && registry != null) item("provider-no-results") {
                SettingsNote(if (providers.isEmpty()) "还没有提供商" else "没有匹配的提供商")
                if (selectedSlots == null) ProviderActionButton(if (providers.isEmpty()) "添加提供商" else "查看全部", {
                    if (providers.isEmpty()) directory.showTemplates = true else { onQuery(""); directory.filter = 0 }
                }, Modifier.padding(horizontal = 16.dp), enabled = providers.isNotEmpty() || addEnabled)
            }
            if (selectedSlots != null) item("provider-count") {
                val grouped = LocalSettingsPageStyle.current
                val titleStyle = MiuixTheme.textStyles.body2.copy(
                    fontSize = if (grouped) 13.sp else 14.sp,
                    fontWeight = if (grouped) FontWeight.Medium else FontWeight.SemiBold)
                val titleColor = if (grouped) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.onSurface
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                    .padding(top = if (grouped) 16.dp else 20.dp, bottom = if (grouped) 1.dp else 2.dp)) {
                    Text("已选择 ${selectedSlots.size} 个", style = titleStyle,
                        color = titleColor, modifier = Modifier.weight(1f).alignByBaseline()
                            .testTag("provider-count-title").padding(vertical = 8.dp))
                    run {
                        val visibleIds = rows.map { it.slotId }.toSet()
                        val allSelected = visibleIds.isNotEmpty() && selectedSlots.containsAll(visibleIds)
                        Text(text = if (allSelected) "取消全选" else "全选", style = titleStyle,
                            color = titleColor.copy(alpha = if (enabled && visibleIds.isNotEmpty()) 1f else .38f),
                            modifier = Modifier.alignByBaseline().testTag("provider-select-all")
                                .clickable(enabled = enabled && visibleIds.isNotEmpty(), role = Role.Button,
                                    onClick = { onSelectionChange(if (allSelected) selectedSlots - visibleIds else selectedSlots + visibleIds) })
                                .padding(vertical = 8.dp))
                        Text(text = "反选", style = titleStyle,
                            color = titleColor.copy(alpha = if (enabled && visibleIds.isNotEmpty()) 1f else .38f),
                            modifier = Modifier.alignByBaseline().padding(start = 12.dp).testTag("provider-invert-selection")
                                .clickable(enabled = enabled && visibleIds.isNotEmpty(), role = Role.Button,
                                    onClick = { onSelectionChange((selectedSlots - visibleIds) + (visibleIds - selectedSlots)) })
                                .padding(vertical = 8.dp))
                    }
                }
            }
            rows.forEachIndexed { index, registration -> item(registration.slotId) {
                val info = summaries[registration.slotId]
                val brand = remember(registration.name, info) { info?.brandFor(registration.name) }
                ProviderGroupItem(first = index == 0, last = index == rows.lastIndex) {
                    Row(Modifier.fillMaxWidth().testTag("provider-open-${registration.slotId}").semantics {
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
                            onLongClick = { if (enabled && selectedSlots == null) onSelect(registration) }).heightIn(min = 70.dp).padding(start = 16.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        ProviderMark(brand, 44.dp)
                        Column(Modifier.weight(1f).padding(start = 12.dp, end = 5.dp).modelNameOpticalAlignment()) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(registration.name, modifier = Modifier.weight(1f, fill = false), fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (currentProviderSlotId == registration.slotId && selectedSlots == null) {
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
                                Text(listOfNotNull(format, card.modelCount?.let { "$it 个模型" }).joinToString(" · "),
                                    fontSize = 13.sp, lineHeight = 19.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (selectedSlots != null) {
                            val checked = registration.slotId in selectedSlots
                            val colors = MiuixTheme.colorScheme
                            Box(Modifier.size(24.dp).clip(CircleShape)
                                .background(if (checked) DaiyuPalette.selectionAccent else colors.surfaceVariant)
                                .testTag("provider-selection-${registration.slotId}"), contentAlignment = Alignment.Center) {
                                if (checked) DaiyuIcon(DaiyuIcons.Check, null, tint = colors.onPrimary, size = 18.dp)
                            }
                        } else {
                            SettingsSwitch(registration.enabled, { onToggle(registration) },
                                modifier = Modifier.testTag("provider-toggle-${registration.slotId}")
                                    .semantics { contentDescription = "启用 ${registration.name}" }, enabled = enabled, colors = providerSwitchColors())
                            DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = MiuixTheme.colorScheme.onSurfaceVariantSummary, size = 16.dp)
                        }
                    }
                }
            } }
        }
    }) {
        if (selectedSlots != null) WidePageContent(fillHeight = false) { sidePadding ->
            Row(Modifier.fillMaxWidth().horizontalCutoutPadding().padding(horizontal = sidePadding)
                .navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("provider-selection-actions"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val accents = resolveAppearanceActions(LocalAppearanceDark.current)
                TextButton(text = "取消", enabled = enabled, onClick = onCancelSelection,
                    colors = ButtonDefaults.textButtonColors(
                        color = accents.secondaryContainer.compositeOver(settingsPageBackground()), textColor = accents.onSecondary),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("provider-cancel-selection")
                        .semantics { this[RetainedListSelectionAction] = onCancelSelection })
                TextButton(text = "删除", enabled = enabled && selectedSlots.isNotEmpty(), onClick = onDeleteSelected,
                    colors = deletionButtonColors(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("provider-delete-selected")
                        .semantics { this[RetainedListSelectionAction] = onDeleteSelected })
            }
        }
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
