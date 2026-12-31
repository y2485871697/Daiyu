package app.daiyu.android.ui.screens.stats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.Text as StyledText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R
import app.daiyu.android.data.repository.ModelUsageModelUi
import app.daiyu.android.data.repository.ModelUsageSnapshot
import app.daiyu.android.data.repository.UsageStatsSnapshot
import app.daiyu.android.data.repository.UsageTokenMetrics
import app.daiyu.android.data.repository.formatStatCount
import app.daiyu.android.data.repository.formatTokenCount
import app.daiyu.android.data.repository.heatmapAlpha
import app.daiyu.android.data.repository.heatmapQuartiles
import app.daiyu.android.data.repository.tokenSumAvailable
import app.daiyu.android.ui.components.UsageAction
import app.daiyu.android.ui.components.UsageBody as Text
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import app.daiyu.android.ui.screens.settings.SettingsScaffoldPage
import app.daiyu.android.ui.screens.settings.providerTabColors
import app.daiyu.android.ui.screens.settings.settingsDisclosureRotation
import app.daiyu.android.ui.screens.settings.settingsPageBackground
import app.daiyu.android.ui.screens.stats.StatsUsageSurface as Card
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle as JavaTextStyle
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator

private enum class UsageStatsTab { Overview, Models }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UsageStatsScreen(
    onBack: () -> Unit,
    load: suspend ((UsageStatsSnapshot) -> Unit) -> UsageStatsSnapshot,
) {
    BackHandler(onBack = onBack)
    var stats by remember { mutableStateOf(UsageStatsSnapshot(isLoading = true)) }
    var selectedTab by remember { mutableStateOf(UsageStatsTab.Overview) }
    var loadFailed by remember { mutableStateOf(false) }
    var loadAttempt by remember { mutableStateOf(0) }

    val overviewList = rememberLazyListState()
    val modelsList = rememberLazyListState()
    val listState = if (selectedTab == UsageStatsTab.Models) modelsList else overviewList

    LaunchedEffect(loadAttempt) {
        loadFailed = false
        stats = UsageStatsSnapshot(isLoading = true)
        try {
            // The synchronous database transaction stays on its IO thread. Only this effect
            // applies snapshots, in order, and navigation cancels the producer with the page.
            channelFlow<UsageStatsSnapshot> {
                val complete = load { preview -> trySend(preview) }
                send(complete)
            }.flowOn(Dispatchers.IO).collect { stats = it }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
            stats = UsageStatsSnapshot()
        }
    }

    // Keep the model projection and filters alive while the overview tab is visible.
    val modelContent = if (!stats.isLoading && !loadFailed)
        modelUsageContent(stats) else null
    SettingsScaffoldPage(
        title = stringResource(R.string.stats_page_title),
        compactTitle = true,
        listState = listState,
        onBack = onBack,
        modifier = Modifier.testTag("usage-stats-screen"),
    ) {
        if (loadFailed) item(key = "load_error") {
            Column(Modifier.padding(16.dp)) {
                Text("暂时无法读取用量", modifier = Modifier.testTag("usage-error"))
                UsageAction(text = "重试", modifier = Modifier.testTag("usage-retry"), onClick = { loadAttempt++ })
            }
        }
        if (loadFailed) return@SettingsScaffoldPage
        stickyHeader(key = "tabs") {
            UsageStatsTabs(
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier
                    // Lazy headers pin at the window edge, above the scaffold's top inset.
                    .offset {
                        val header = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "tabs" }
                        IntOffset(0, -(header?.offset ?: 0))
                    }
                    .background(settingsPageBackground())
                    .padding(start = 29.dp, end = 29.dp, top = 3.dp, bottom = 16.dp),
            )
        }
        if (stats.isLoading) {
            item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(modifier = Modifier.testTag("usage-loading"))
                }
            }
        } else if (selectedTab == UsageStatsTab.Models) {
            modelContent?.invoke(this)
        } else {
            item(key = "heatmap") {
                Card(modifier = Modifier.padding(horizontal = statsInset()).padding(bottom = 13.dp).testTag("usage-heatmap")) {
                    Column(
                        modifier = Modifier.padding(statsInset()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ChatHeatmap(conversationsPerDay = stats.conversationsPerDay, available = stats.heatmapAvailable)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.stats_page_heatmap_less),
                                fontSize = 12.sp,
                                color = statsColors().muted,
                            )
                            listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { alpha ->
                                HeatmapCell(alpha = alpha, sizeDp = 11)
                            }
                            Text(
                                text = stringResource(R.string.stats_page_heatmap_more),
                                fontSize = 12.sp,
                                color = statsColors().muted,
                            )
                        }
                    }
                }
            }
            item(key = "grid") {
                StatsGrid(
                    stats = stats,
                    modifier = Modifier.padding(horizontal = statsInset()).testTag("usage-overview-grid"),
                )
            }
        }
    }
}

@Composable
private fun UsageStatsTabs(
    selected: UsageStatsTab,
    onSelect: (UsageStatsTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = statsColors().dark
    val track = if (dark) providerTabColors(false).color else Color(0xFFE8E8EF)
    val thumb = if (dark) providerTabColors(true).color else Color.White
    val position by animateFloatAsState(
        if (selected == UsageStatsTab.Models) 1f else 0f,
        tween(230, easing = CubicBezierEasing(.2f, .72f, .36f, 1f)), label = "usage-tab-slider",
    )
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.widthIn(max = 310.dp).fillMaxWidth().background(track, RoundedCornerShape(16.dp))) {
            Box(Modifier.matchParentSize().padding(3.dp)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(.5f)
                    .graphicsLayer { translationX = direction * size.width * position }
                    .shadow(if (dark) 0.dp else 2.dp, RoundedCornerShape(13.dp))
                    .background(thumb, RoundedCornerShape(13.dp)))
            }
            Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
                UsageTabButton(stringResource(R.string.stats_tab_overview), Icons.Rounded.Forum,
                    selected == UsageStatsTab.Overview) { onSelect(UsageStatsTab.Overview) }
                UsageTabButton(stringResource(R.string.stats_tab_models), Icons.Rounded.ViewInAr,
                    selected == UsageStatsTab.Models) { onSelect(UsageStatsTab.Models) }
            }
        }
    }
}

@Composable
private fun RowScope.UsageTabButton(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = statsColors()
    val tint = when {
        colors.dark -> providerTabColors(selected).textColor
        selected -> colors.accent
        else -> Color(0xFF5B5A68)
    }
    Row(
        modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("usage-tab:$label")
            .selectable(selected = selected, role = Role.Tab,
                interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(17.dp), tint = tint)
        Text(label, color = tint, fontSize = 14.sp, textAlign = TextAlign.Center,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
    }
}

@Composable
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick,
    )

private data class ProviderSummary(val firstModel: Int, val total: Long?)

private class ModelReport(val filtered: ModelUsageSnapshot, val tokens: UsageTokenMetrics) {
    // Use the same filtered order for the chart, model dots and grouped lazy rows.
    val segments = filtered.shares(tokens.total)
    val amounts = filtered.models.map { if (it.totalAvailable) it.totalTokens else null }
    val summaries = buildList {
        var offset = 0
        for (provider in filtered.providers) {
            val end = offset + provider.models.size
            val values = amounts.subList(offset, end)
            val total = if (values.none { it == null } && values.tokenSumAvailable { it ?: 0L })
                values.sumOf { it ?: 0L } else null
            add(ProviderSummary(offset, total))
            offset = end
        }
    }
}

@Composable
private fun ModelShareBar(report: ModelReport) {
    val total = report.tokens.total?.takeIf { it > 0L } ?: return
    ModelShareScrubber(report.segments, total)
}

@Composable
private fun modelUsageContent(stats: UsageStatsSnapshot): LazyListScope.() -> Unit {
    val usage = stats.modelUsage
    var filterExpanded by remember { mutableStateOf(false) }
    var expandedModels by remember { mutableStateOf(emptySet<String>()) }
    var startBound by remember { mutableStateOf(UsageTimeBound()) }
    var endBound by remember { mutableStateOf(UsageTimeBound()) }
    var selectedPreset by remember { mutableStateOf<UsageFilterPreset?>(null) }
    val projectionKey = remember(usage, stats.tokenAccountingAvailable, startBound, endBound) { Any() }
    val projection = key(projectionKey) {
        val prepared by produceState<ModelReport?>(null,
            usage, stats.tokenAccountingAvailable, startBound, endBound) {
            value = withContext(Dispatchers.Default) {
                val filtered = usage.filtered(startBound.toMillis(endOfBound = false), endBound.toMillis(endOfBound = true))
                ModelReport(filtered, stats.modelTokens(filtered))
            }
        }
        prepared
    }
    return {
        item(key = "model-usage-filter") {
            Box(Modifier.testTag("usage-model-pane")) {
                ModelUsageFilterCard(start = startBound, end = endBound,
                    preferred = selectedPreset, expanded = filterExpanded,
                    onExpand = { filterExpanded = !filterExpanded },
                    onChange = { from, to, preset ->
                        startBound = from
                        endBound = to
                        selectedPreset = preset
                    },
                    modifier = Modifier.padding(horizontal = statsInset()).padding(bottom = 13.dp))
            }
        }
        val current = projection
        if (current == null) {
            item(key = "model-usage-loading") {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(modifier = Modifier.testTag("usage-model-loading"))
                }
            }
        } else {
            val filtered = current.filtered
            val tokens = current.tokens
            item(key = "model-usage-total") {
                Card(Modifier.padding(horizontal = statsInset()).padding(bottom = 13.dp).testTag("usage-model-total")) {
                    val colors = statsColors()
                    Column(Modifier.padding(statsInset()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val totalLabel = stringResource(R.string.stats_page_token_total)
                        Row(Modifier.fillMaxWidth().testTag("usage-model-metric:$totalLabel"),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.stats_model_total_title), color = colors.text,
                                modifier = Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text(formatStatsTokens(tokens.total), color = colors.total,
                                fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                        }
                        ModelShareBar(current)
                        UsageTokenRows(tokens, showInclusiveInput = true)
                    }
                }
            }
            if (filtered.providers.isEmpty() && (startBound.isSet || endBound.isSet)) {
                item(key = "model-usage-empty") {
                    Card(Modifier.padding(horizontal = statsInset())) {
                        Text(stringResource(R.string.stats_model_filter_empty), color = statsColors().muted,
                            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(28.dp))
                    }
                }
            }
            filtered.providers.forEachIndexed { providerIndex, provider ->
                val summary = current.summaries[providerIndex]
                item(key = "usage-provider:${provider.id}") {
                    ModelUsageGroupPart(first = true, last = provider.models.isEmpty()) {
                        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            StatsTile(Icons.Rounded.Dns, if (providerIndex % 2 == 0) StatsTone.Purple else StatsTone.Teal)
                            StyledText(provider.name, color = statsColors().text, modifier = Modifier.weight(1f),
                                fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(formatStatsTokens(summary.total), color = statsColors().muted, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                itemsIndexed(provider.models, key = { _, model -> "usage-model:${provider.id}/${model.id}" }) { index, model ->
                    val id = "${provider.id}/${model.id}"
                    ModelUsageGroupPart(first = false, last = index == provider.models.lastIndex) {
                        ModelUsageRow(model = model, tint = statsColors().modelTint(summary.firstModel + index),
                            expanded = id in expandedModels, onToggle = {
                                expandedModels = if (id in expandedModels) expandedModels - id else expandedModels + id
                            })
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelUsageGroupPart(first: Boolean, last: Boolean, content: @Composable () -> Unit) {
    Column(Modifier.padding(horizontal = statsInset()).padding(bottom = if (last) 13.dp else 0.dp)
        .fillMaxWidth().statsSurface(first = first, last = last)
        .padding(horizontal = statsInset()).padding(bottom = if (last) 4.dp else 0.dp)) {
        content()
    }
}

private enum class UsageBoundSide { Start, End }

@Composable
private fun ModelUsageFilterCard(
    start: UsageTimeBound,
    end: UsageTimeBound,
    preferred: UsageFilterPreset?,
    expanded: Boolean,
    onExpand: () -> Unit,
    onChange: (UsageTimeBound, UsageTimeBound, UsageFilterPreset?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = statsColors()
    var pickerSide by remember { mutableStateOf<UsageBoundSide?>(null) }
    val today = LocalDate.now()
    val selected = remember(start, end, preferred, today) {
        matchingUsageFilterPreset(start, end, today, preferred = preferred)
    }
    val filtered = start.isSet || end.isSet
    val summary = when {
        !expanded && selected != null -> stringResource(selected.label())
        expanded && start.date != null && end.date != null -> usageDayCount(start.date, end.date)
        expanded && filtered -> ""
        !filtered -> stringResource(R.string.stats_model_filter_all)
        else -> listOf(start, end).joinToString(" – ") { formatUsageDate(it.date) ?: "…" }
    }
    Card(modifier.testTag("usage-model-filter")) {
        Column(Modifier.padding(horizontal = statsInset(), vertical = 5.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickableNoRipple(onExpand)
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.CalendarMonth, null, Modifier.size(19.dp), tint = colors.accent)
                Spacer(Modifier.width(7.dp))
                Text(stringResource(R.string.stats_model_filter_title), color = colors.text, fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold)
                Text(summary, color = if (colors.dark) colors.toolbar else colors.accent, fontSize = 13.sp, textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f).padding(horizontal = 5.dp))
                if (expanded && filtered) {
                    Text(stringResource(R.string.stats_model_filter_clear), fontSize = 12.sp,
                        color = colors.accent, modifier = Modifier.clickableNoRipple {
                            onChange(UsageTimeBound(), UsageTimeBound(), null)
                        }.padding(horizontal = 5.dp, vertical = 12.dp))
                }
                Icon(Icons.Rounded.ChevronRight, null, tint = colors.muted,
                    modifier = Modifier.size(18.dp).settingsDisclosureRotation(expanded))
            }
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatsDivider()
                    UsageFilterPresetRow(selected, filtered) { preset ->
                        if (preset == null) onChange(UsageTimeBound(), UsageTimeBound(), null)
                        else {
                            val (from, to) = usageFilterPresetRange(preset, LocalDate.now())
                            onChange(UsageTimeBound.from(from), UsageTimeBound.from(to), preset)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageBoundChip(stringResource(R.string.stats_model_filter_start), start, Modifier.weight(1f)) {
                            pickerSide = UsageBoundSide.Start
                        }
                        UsageBoundChip(stringResource(R.string.stats_model_filter_end), end, Modifier.weight(1f)) {
                            pickerSide = UsageBoundSide.End
                        }
                    }
                }
            }
        }
    }
    pickerSide?.let { side ->
        UsageDateRangePicker(start.date, end.date, editEnd = side == UsageBoundSide.End,
            onDismiss = { pickerSide = null },
            onConfirm = { from, to ->
                onChange(UsageTimeBound(from), UsageTimeBound(to), preferred)
                pickerSide = null
            })
    }
}

private fun UsageFilterPreset.label(): Int = when (this) {
    UsageFilterPreset.Today -> R.string.stats_model_filter_preset_today
    UsageFilterPreset.Last7Days -> R.string.stats_model_filter_preset_7d
    UsageFilterPreset.ThisWeek -> R.string.stats_model_filter_preset_week
    UsageFilterPreset.Last30Days -> R.string.stats_model_filter_preset_30d
    UsageFilterPreset.ThisMonth -> R.string.stats_model_filter_preset_month
}

@Composable
private fun UsageFilterPresetRow(
    selected: UsageFilterPreset?,
    filtered: Boolean,
    onSelect: (UsageFilterPreset?) -> Unit,
) {
    val colors = statsColors()
    val rows = remember { (listOf<UsageFilterPreset?>(null) + UsageFilterPreset.entries).chunked(3) }
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        rows.forEach { presets ->
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                presets.forEach { preset ->
                    val active = if (preset == null) !filtered else selected == preset
                    Box(Modifier.weight(1f).heightIn(min = 38.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (active) colors.primary else colors.bubble)
                        .selectable(selected = active, role = Role.RadioButton,
                            interactionSource = remember { MutableInteractionSource() }, indication = null,
                            onClick = { onSelect(preset) }).padding(5.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(preset?.label() ?: R.string.stats_model_filter_all), fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) colors.onPrimary else colors.toolbar, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageBoundChip(label: String, bound: UsageTimeBound, modifier: Modifier, onClick: () -> Unit) {
    val colors = statsColors()
    Column(modifier.clip(RoundedCornerShape(12.dp)).clickableNoRipple(onClick)
        .heightIn(min = 50.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        Text(label, color = colors.toolbar, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth().background(colors.bubble, RoundedCornerShape(10.dp))
            .padding(horizontal = 5.dp, vertical = 9.dp), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically) {
            Text(formatUsageDate(bound.date) ?: stringResource(R.string.stats_model_filter_datetime_placeholder),
                modifier = Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium,
                fontSize = 13.sp, textAlign = TextAlign.Center, color = if (bound.isSet) colors.text else colors.muted)
            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(17.dp), tint = colors.accent)
        }
    }
}

private val usageDateFormatter = DateTimeFormatter.ofPattern("yyyy.MM.dd")
internal fun formatUsageDate(date: LocalDate?): String? = date?.format(usageDateFormatter)

@Composable
internal fun usageDayCount(start: LocalDate, end: LocalDate): String {
    val days = (end.toEpochDay() - start.toEpochDay() + 1).toInt()
    return pluralStringResource(R.plurals.stats_model_filter_days, days, days)
}

@Composable
private fun ModelUsageRow(
    model: ModelUsageModelUi,
    tint: Color,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = statsColors()
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 53.dp).clickableNoRipple(onToggle)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            StyledText(model.displayName, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 7.dp))
            Text(formatStatsTokens(model.totalTokens.takeIf { model.totalAvailable }),
                color = colors.toolbar, fontWeight = FontWeight.Medium)
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .size(18.dp).settingsDisclosureRotation(expanded),
                tint = colors.muted,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.padding(bottom = 12.dp).background(colors.bubble, RoundedCornerShape(15.dp))
                    .padding(13.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                UsageTokenRows(remember(model) { model.metrics }, showInclusiveInput = false)
                ModelMetricRow(
                    label = stringResource(R.string.stats_model_daily_avg),
                    value = formatStatsTokens(model.dailyAverageTokens),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_model_conversation_avg),
                    value = formatStatsTokens(model.conversationAverageTokens),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_model_conversations),
                    value = formatStatCount(model.conversationCount.toLong()),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_model_active_days),
                    value = formatStatCount(model.activeDays.toLong()),
                )
            }
        }
    }
}

@Composable
private fun ModelMetricRow(label: String, value: String, highlight: Boolean = false) {
    val colors = statsColors()
    Row(
        modifier = Modifier.fillMaxWidth().testTag("usage-model-metric:$label"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f).padding(end = 4.dp),
            style = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
            color = colors.muted,
        )
        Text(
            text = value,
            color = if (highlight && !colors.dark) colors.accent else colors.text,
            style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun ChatHeatmap(conversationsPerDay: Map<LocalDate, Int>, available: Boolean) {
    ConversationHeatmap(conversationsPerDay, available, LocalDate.now())
}

@Composable
internal fun ConversationHeatmap(
    conversationsPerDay: Map<LocalDate, Int>,
    available: Boolean,
    today: LocalDate,
    scrollState: ScrollState = rememberScrollState(initial = Int.MAX_VALUE),
) {
    val startSunday = today
        .with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        .minusWeeks(52)
    val numWeeks = 53
    val (q1, q2, q3) = remember(conversationsPerDay) { heatmapQuartiles(conversationsPerDay.values) }
    val cellSize = 11.dp
    val cellSpacing = 2.dp
    val dowLabels = listOf(
        "",
        stringResource(R.string.stats_page_dow_mon),
        "",
        stringResource(R.string.stats_page_dow_wed),
        "",
        stringResource(R.string.stats_page_dow_fri),
        "",
    )
    val colors = statsColors()
    val unavailableDescription = stringResource(R.string.stats_page_heatmap_unavailable)
    var picked by remember(today, available) { mutableStateOf<LocalDate?>(null) }
    fun pick(date: LocalDate) {
        if (available && !date.isAfter(today)) picked = if (picked == date) null else date
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.stats_page_heatmap_title), modifier = Modifier.weight(1f),
            color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        picked?.let { date ->
            Row(Modifier.testTag("usage-heatmap-picked").clickableNoRipple { picked = null }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("${formatUsageDate(date)} · ${conversationsPerDay[date] ?: 0}", color = colors.accent, fontSize = 12.sp)
                Icon(Icons.Rounded.Close, null, Modifier.padding(start = 3.dp).size(14.dp), tint = colors.accent)
            }
        }
    }

    Row(
        modifier = Modifier.testTag("usage-heatmap-grid").semantics {
            if (!available) stateDescription = unavailableDescription
        },
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            modifier = Modifier.width(12.dp),
            verticalArrangement = Arrangement.spacedBy(cellSpacing),
        ) {
            dowLabels.forEach { label ->
                Box(
                    modifier = Modifier.size(cellSize),
                    contentAlignment = Alignment.Center,
                ) {
                    if (label.isNotEmpty()) {
                        Text(
                            text = label,
                            fontSize = 8.sp,
                            color = colors.muted,
                        )
                    }
                }
            }
        }
        Column(
            modifier = Modifier.horizontalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val locale = LocalConfiguration.current.locales[0]
            val months = remember(startSunday, locale) {
                (0 until numWeeks).mapNotNull { week ->
                    // The week contains the first of a month iff Saturday is in its first seven days.
                    val saturday = startSunday.plusWeeks(week.toLong()).plusDays(6)
                    if (saturday.dayOfMonth > 7) return@mapNotNull null
                    val label = if (saturday.monthValue == 1) {
                        saturday.year.toString()
                    } else {
                        saturday.month.getDisplayName(JavaTextStyle.SHORT, locale)
                    }
                    week to label
                }
            }
            Layout(content = {
                months.forEach { (week, label) ->
                    Text(label, modifier = Modifier.testTag("usage-heatmap-month:$week"),
                        fontSize = 9.sp, color = colors.muted, maxLines = 1)
                }
            }) { measurables, constraints ->
                // Match the grid's separately rounded cells and gaps, not a rounded total in dp.
                val cell = cellSize.roundToPx()
                val gap = cellSpacing.roundToPx()
                val pitch = cell + gap
                val labels = measurables.map { it.measure(constraints) }
                val height = maxOf(14.dp.roundToPx(), labels.maxOfOrNull { it.height } ?: 0)
                val inset = 1.dp.roundToPx()
                layout(numWeeks * pitch - gap, height) {
                    // Follow the visible week centers during scrolling, without remeasuring text.
                    val start = scrollState.value
                    val end = start + scrollState.viewportSize
                    var nextFree = start + inset
                    labels.forEachIndexed { index, label ->
                        val center = months[index].first * pitch + cell / 2
                        if (center !in start until end) return@forEachIndexed
                        val last = end - inset - label.width
                        if (last < nextFree) return@forEachIndexed
                        val x = (center - label.width / 2).coerceIn(nextFree, last)
                        label.placeRelative(x, height - label.height)
                        nextFree = x + gap + label.width
                    }
                }
            }
            // One hit target for the grid; don't expand 371 tiny tap areas into adjacent days.
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Row(Modifier.pointerInput(today, available, rtl) {
                if (!available) return@pointerInput
                val pitch = cellSize.roundToPx() + cellSpacing.roundToPx()
                detectTapGestures { point ->
                    val x = if (rtl) size.width - point.x else point.x
                    val week = (x / pitch).toInt()
                    val day = (point.y / pitch).toInt()
                    if (week in 0 until numWeeks && day in 0..6) pick(startSunday.plusDays((week * 7 + day).toLong()))
                }
            }, horizontalArrangement = Arrangement.spacedBy(cellSpacing)) {
                for (weekIdx in 0 until numWeeks) {
                    Column(verticalArrangement = Arrangement.spacedBy(cellSpacing)) {
                        for (dow in 0..6) {
                            val date = startSunday.plusDays((weekIdx * 7 + dow).toLong())
                            val isFuture = date.isAfter(today)
                            val count = if (isFuture) 0 else (conversationsPerDay[date] ?: 0)
                            HeatmapCell(
                                alpha = heatmapAlpha(count, q1, q2, q3, isFuture),
                                sizeDp = cellSize.value.toInt(),
                                unknown = !available && !isFuture,
                                picked = picked == date,
                                modifier = Modifier.testTag("usage-heatmap-cell:$date").semantics {
                                    if (available && !isFuture) {
                                        contentDescription = "$date · $count"
                                        selected = picked == date
                                        onClick { pick(date); true }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeatmapCell(
    alpha: Float,
    sizeDp: Int,
    unknown: Boolean = false,
    picked: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = statsColors()
    val color = when {
        unknown -> colors.heatmapEmpty
        alpha < 0f -> colors.bubble.copy(alpha = 0.3f)
        !colors.dark -> when (alpha) {
            0f -> Color(0xFFE8E8F0)
            .25f -> Color(0xFFD1BFEB)
            .5f -> Color(0xFFAD8AD6)
            .75f -> Color(0xFF8157B2)
            else -> Color(0xFF54337E)
        }
        alpha == 0f -> colors.heatmapEmpty
        else -> colors.accent.copy(alpha = alpha)
    }
    Box(
        modifier = modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(color)
            .then(if (picked) Modifier.border(1.5.dp, colors.text, RoundedCornerShape(2.dp)) else Modifier)
            .then(if (unknown) Modifier.border(0.5.dp, colors.line, RoundedCornerShape(2.dp)) else Modifier),
    )
}

@Composable
private fun UsageTokenRows(tokens: UsageTokenMetrics, showInclusiveInput: Boolean) {
    if (!showInclusiveInput) ModelMetricRow(stringResource(R.string.stats_page_token_total), formatStatsTokens(tokens.total))
    if (showInclusiveInput) ModelMetricRow("输入（含缓存）", formatStatsTokens(tokens.input))
    ModelMetricRow(stringResource(R.string.stats_page_fresh_input_tokens), tokens.freshInputText())
    ModelMetricRow(stringResource(R.string.stats_page_output_tokens), formatStatsTokens(tokens.output))
    ModelMetricRow(stringResource(R.string.stats_page_cached_tokens), formatStatsTokens(tokens.reportedCached))
    ModelMetricRow(stringResource(R.string.stats_page_cache_creation_tokens), formatStatsTokens(tokens.reportedCreation))
    if (showInclusiveInput) StatsDivider()
    ModelMetricRow(stringResource(R.string.stats_model_cache_hit_rate), tokens.cacheHitRateText(), highlight = showInclusiveInput)
}

private fun UsageTokenMetrics.freshInputText(): String {
    val count = freshInput ?: return "0"
    return (if (cached == null && input != 0L) "≈" else "") + formatStatsTokens(count)
}

private fun UsageTokenMetrics.cacheHitRateText(): String {
    val reads = reportedCached ?: return "0"
    val prompt = input?.takeIf { it > 0L } ?: return "0"
    return (if (cached == null) "≈" else "") + formatCacheHitRate(reads, prompt)
}

@Composable
private fun StatsGrid(stats: UsageStatsSnapshot, modifier: Modifier = Modifier) {
    val tokens = stats.overviewTokens
    val currentTokens = stats.currentAccountingTokens
    fun scoped(current: Long?, lifetime: Long?): String = if (currentTokens == null) formatStatsTokens(lifetime)
        else formatCurrentLifetime(formatStatsTokens(current), formatStatsTokens(lifetime))
    val gap = if (LocalConfiguration.current.screenWidthDp <= 370) 9.dp else 11.dp
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(gap),
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
        ) {
            StatCard(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                icon = Icons.Rounded.Forum,
                label = stringResource(R.string.stats_page_total_conversations),
                value = formatCurrentLifetime(
                    current = if (stats.currentDataAvailable) formatStatCount(stats.currentConversations.toLong()) else "0",
                    lifetime = if (stats.lifetimeAccountingAvailable) formatStatCount(stats.lifetimeConversations.toLong()) else "0",
                ),
            )
            StatCard(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                icon = Icons.Rounded.ChatBubbleOutline,
                tone = StatsTone.Teal,
                label = stringResource(R.string.stats_page_total_messages),
                value = if (stats.messagesPending) "…" else formatCurrentLifetime(
                    current = if (stats.currentDataAvailable) formatStatCount(stats.currentMessages.toLong()) else "0",
                    lifetime = if (stats.lifetimeAccountingAvailable) formatStatCount(stats.lifetimeMessages.toLong()) else "0",
                ),
            )
        }
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Add,
            stringResource(R.string.stats_page_token_total), scoped(currentTokens?.total, tokens.total), total = true)
        Row(horizontalArrangement = Arrangement.spacedBy(gap), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max)) {
            StatCard(Modifier.weight(1f).fillMaxHeight(), Icons.Rounded.Keyboard, "输入（含缓存）", scoped(currentTokens?.input, tokens.input), StatsTone.Blue)
            StatCard(Modifier.weight(1f).fillMaxHeight(), Icons.AutoMirrored.Rounded.Notes,
                stringResource(R.string.stats_page_output_tokens), scoped(currentTokens?.output, tokens.output), StatsTone.Rose)
        }
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Keyboard,
            stringResource(R.string.stats_page_fresh_input_tokens),
            if (currentTokens == null) tokens.freshInputText()
            else formatCurrentLifetime(currentTokens.freshInputText(), tokens.freshInputText()), StatsTone.Blue)
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Bolt,
            stringResource(R.string.stats_page_cached_tokens), scoped(currentTokens?.reportedCached, tokens.reportedCached), StatsTone.Amber)
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Edit,
            stringResource(R.string.stats_page_cache_creation_tokens), scoped(currentTokens?.reportedCreation, tokens.reportedCreation), StatsTone.Teal)
        StatCard(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            icon = Icons.Rounded.RocketLaunch,
            label = stringResource(R.string.stats_page_launch_count),
            value = if (stats.lifetimeAccountingAvailable) formatStatCount(stats.launchCount.toLong()) else "0",
        )
    }
}

private fun formatStatsTokens(value: Long?): String = formatTokenCount(value ?: 0L)

private fun formatCurrentLifetime(current: String, lifetime: String): String =
    if (current == lifetime) current else "$current / $lifetime"

@Composable
private fun StatCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    value: String,
    tone: StatsTone = StatsTone.Purple,
    total: Boolean = false,
) {
    val colors = statsColors()
    val compact = LocalConfiguration.current.screenWidthDp <= 370
    val size = when {
        total -> if (compact) 18.sp else 20.sp
        compact -> 15.sp
        else -> 17.sp
    }
    val number = buildAnnotatedString {
        append(value.substringBefore(" / "))
        if (" / " in value) {
            withStyle(SpanStyle(color = if (colors.dark) colors.text else Color(0xFF595568),
                fontSize = size * .86f, fontWeight = FontWeight.Medium)) {
                append(" / ")
                append(value.substringAfter(" / "))
            }
        }
    }
    Card(modifier = modifier.testTag("usage-stat:$label"), total = total) {
        val padding = if (compact) 12.dp else 14.dp
        if (total) {
            Row(Modifier.fillMaxWidth().padding(padding), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatsTile(icon, tone)
                Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.text)
                StyledText(number, modifier = Modifier.weight(1f), color = colors.total, textAlign = TextAlign.End,
                    fontSize = size, lineHeight = size * 1.32f, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
                    StatsTile(icon, tone)
                    Text(label, color = colors.muted, fontSize = if (compact) 12.sp else 13.sp,
                        fontWeight = FontWeight.Medium)
                }
                StyledText(number, color = colors.text, fontSize = size, lineHeight = size * 1.32f,
                    fontWeight = FontWeight.SemiBold, letterSpacing = (-.35).sp)
            }
        }
    }
}
