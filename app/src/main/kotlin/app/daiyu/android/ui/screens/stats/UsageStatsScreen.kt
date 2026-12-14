package app.daiyu.android.ui.screens.stats

import app.daiyu.android.ui.screens.settings.providerTabColors
import app.daiyu.android.ui.screens.settings.settingsDisclosureRotation
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import app.daiyu.android.ui.haptics.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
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
import app.daiyu.android.ui.screens.settings.SettingsScaffoldPage
import app.daiyu.android.ui.haptics.TouchHaptics
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle as JavaTextStyle
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import app.daiyu.android.ui.components.UsageSurface as Card
import app.daiyu.android.ui.components.UsageAction
import app.daiyu.android.ui.components.UsageMetric
import app.daiyu.android.ui.components.usageCardSurface
import app.daiyu.android.ui.components.usagePalette
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import app.daiyu.android.ui.components.UsageBody as Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class UsageStatsTab { Overview, Models }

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
        item(key = "tabs") {
            UsageStatsTabs(
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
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
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).testTag("usage-heatmap")) {
                    Column(
                        modifier = Modifier.padding(7.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.stats_page_heatmap_title),
                            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        )
                        ChatHeatmap(conversationsPerDay = stats.conversationsPerDay, available = stats.heatmapAvailable)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.stats_page_heatmap_less),
                                fontSize = 12.sp,
                                color = usagePalette().muted,
                            )
                            listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { alpha ->
                                HeatmapCell(alpha = alpha, sizeDp = 10)
                            }
                            Text(
                                text = stringResource(R.string.stats_page_heatmap_more),
                                fontSize = 12.sp,
                                color = usagePalette().muted,
                            )
                        }
                    }
                }
            }
            item(key = "grid") {
                StatsGrid(
                    stats = stats,
                    modifier = Modifier.padding(horizontal = 12.dp).testTag("usage-overview-grid"),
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
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UsageTabButton(
            label = stringResource(R.string.stats_tab_overview),
            selected = selected == UsageStatsTab.Overview,
            onClick = { onSelect(UsageStatsTab.Overview) },
        )
        UsageTabButton(
            label = stringResource(R.string.stats_tab_models),
            selected = selected == UsageStatsTab.Models,
            onClick = { onSelect(UsageStatsTab.Models) },
        )
    }
}

@Composable
private fun RowScope.UsageTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val buttonColors = providerTabColors(selected)
    Box(
        modifier = Modifier
            .weight(1f)
            .heightIn(min = 44.dp)
            .testTag("usage-tab:$label")
            .clip(RoundedCornerShape(12.dp))
            .background(buttonColors.color)
            .selectable(
                selected = selected,
                role = Role.Tab,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                TouchHaptics.click(view)
                onClick()
            }
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
            color = buttonColors.textColor,
        )
    }
}


@Composable
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick,
    )

@Composable
private fun modelUsageContent(stats: UsageStatsSnapshot): LazyListScope.() -> Unit {
    val usage = stats.modelUsage
    var expandedModels by remember { mutableStateOf(emptySet<String>()) }
    var startBound by remember { mutableStateOf(UsageTimeBound()) }
    var endBound by remember { mutableStateOf(UsageTimeBound()) }
    var selectedPreset by remember { mutableStateOf<UsageFilterPreset?>(null) }
    val projectionKey = remember(usage, stats.tokenAccountingAvailable, startBound, endBound) { Any() }
    val projection = key(projectionKey) {
        val prepared by produceState<Pair<ModelUsageSnapshot, UsageTokenMetrics>?>(null,
            usage, stats.tokenAccountingAvailable, startBound, endBound) {
            value = withContext(Dispatchers.Default) {
                val filtered = usage.filtered(startBound.toMillis(endOfBound = false), endBound.toMillis(endOfBound = true))
                filtered to stats.modelTokens(filtered)
            }
        }
        prepared
    }
    return {
        item(key = "model-usage-filter") {
            Box(Modifier.testTag("usage-model-pane")) {
                ModelUsageFilterCard(start = startBound, end = endBound,
                    preferred = selectedPreset,
                    onChange = { from, to, preset ->
                        startBound = from
                        endBound = to
                        selectedPreset = preset
                    },
                    modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp))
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
            val (filtered, tokens) = current
            item(key = "model-usage-total") {
                Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).testTag("usage-model-total")) {
                    Column(Modifier.padding(7.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.stats_model_total_title),
                            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium))
                        UsageTokenRows(tokens)
                        ModelMetricRow(stringResource(R.string.stats_model_cache_hit_rate),
                            if (stats.tokenAccountingAvailable && tokens.input != null && tokens.cached != null && tokens.input > 0L)
                                formatCacheHitRate(tokens.cached, tokens.input) else "0")
                    }
                }
            }
            if (filtered.providers.isEmpty() && (startBound.isSet || endBound.isSet)) {
                item(key = "model-usage-empty") {
                    Text(text = stringResource(R.string.stats_model_filter_empty),
                        style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp), color = usagePalette().muted,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                }
            }
            filtered.providers.forEach { provider ->
                item(key = "usage-provider:${provider.id}") {
                    ModelUsageGroupPart(first = true, last = provider.models.isEmpty()) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(text = provider.name, style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                                modifier = Modifier.weight(1f))
                        }
                    }
                }
                itemsIndexed(provider.models, key = { _, model -> "usage-model:${provider.id}/${model.id}" }) { index, model ->
                    val id = "${provider.id}/${model.id}"
                    ModelUsageGroupPart(first = false, last = index == provider.models.lastIndex) {
                        ModelUsageRow(model = model, expanded = id in expandedModels, onToggle = {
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
    Column(Modifier.padding(horizontal = 12.dp).padding(bottom = if (last) 12.dp else 0.dp)
        .fillMaxWidth().usageCardSurface(first = first, last = last)
        .padding(horizontal = 9.dp).padding(top = if (first) 17.dp else 0.dp, bottom = if (last) 17.dp else 0.dp)) {
        content()
    }
}

private enum class UsageBoundSide { Start, End }

@Composable
private fun ModelUsageFilterCard(
    start: UsageTimeBound,
    end: UsageTimeBound,
    preferred: UsageFilterPreset?,
    onChange: (UsageTimeBound, UsageTimeBound, UsageFilterPreset?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = usagePalette()
    var expanded by remember { mutableStateOf(false) }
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
        Column(Modifier.padding(horizontal = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickableNoRipple { expanded = !expanded }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.CalendarMonth, null, Modifier.size(19.dp), tint = colors.accent)
                Spacer(Modifier.width(7.dp))
                Text(stringResource(R.string.stats_model_filter_title), fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold)
                Text(summary, color = colors.toolbar, fontSize = 12.sp, textAlign = TextAlign.End,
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
                Column(Modifier.padding(top = 4.dp, bottom = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    UsageFilterPresetRow(selected) { preset ->
                        val (from, to) = usageFilterPresetRange(preset, LocalDate.now())
                        onChange(UsageTimeBound.from(from), UsageTimeBound.from(to), preset)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        UsageBoundChip(stringResource(R.string.stats_model_filter_start), start, Modifier.weight(1f)) {
                            pickerSide = UsageBoundSide.Start
                        }
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(22.dp), tint = colors.muted)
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
private fun UsageFilterPresetRow(selected: UsageFilterPreset?, onSelect: (UsageFilterPreset) -> Unit) {
    val colors = usagePalette()
    val presets = UsageFilterPreset.entries
    val scroll = rememberScrollState()
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    // Only scroll when large text would otherwise truncate a label.
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
        .background(colors.bubble).padding(4.dp)) {
        val width = maxOf(maxWidth / presets.size, 48.dp * scale)
        val height = 38.dp * scale
        Box(Modifier.horizontalScroll(scroll)) {
            if (selected != null) {
                val index by animateFloatAsState(selected.ordinal.toFloat(), tween(230), label = "usage-preset")
                Box(Modifier.offset { IntOffset((width.roundToPx() * index).roundToInt(), 0) }
                    .size(width, height).background(colors.primary, RoundedCornerShape(12.dp)))
            }
            Row(Modifier.selectableGroup()) {
                presets.forEach { preset ->
                    val active = selected == preset
                    Box(Modifier.size(width, height).selectable(selected = active, role = Role.RadioButton,
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onClick = { onSelect(preset) }), contentAlignment = Alignment.Center) {
                        Text(stringResource(preset.label()), fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) colors.onPrimary else colors.toolbar, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageBoundChip(label: String, bound: UsageTimeBound, modifier: Modifier, onClick: () -> Unit) {
    val colors = usagePalette()
    Column(modifier.clip(RoundedCornerShape(12.dp)).clickableNoRipple(onClick)
        .heightIn(min = 50.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        Text(label, color = colors.toolbar, fontSize = 12.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatUsageDate(bound.date) ?: stringResource(R.string.stats_model_filter_datetime_placeholder),
                modifier = Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium,
                fontSize = 15.sp, textAlign = TextAlign.Center, color = if (bound.isSet) colors.text else colors.muted)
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
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val view = LocalView.current
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickableNoRipple {
                    TouchHaptics.click(view)
                    onToggle()
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = model.displayName,
                style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .size(18.dp).settingsDisclosureRotation(expanded),
                tint = usagePalette().muted,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ModelMetricRow(
                    label = stringResource(R.string.stats_page_token_total),
                    value = formatStatsTokens(model.totalTokens.takeIf { model.totalAvailable }),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_page_fresh_input_tokens),
                    value = formatStatsTokens(model.freshInputTokens.takeIf { model.freshInputAvailable }),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_page_output_tokens),
                    value = formatStatsTokens(model.outputTokens.takeIf { model.outputComplete }),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_page_cached_tokens),
                    value = formatStatsTokens(model.reportedCachedTokens),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_page_cache_creation_tokens),
                    value = formatStatsTokens(model.reportedCreationTokens),
                )
                ModelMetricRow(
                    label = stringResource(R.string.stats_model_cache_hit_rate),
                    value = if (model.cachedComplete && model.inputComplete && model.inputTokens > 0L) formatCacheHitRate(model.cachedTokens, model.inputTokens) else "0",
                )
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
private fun ModelMetricRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("usage-model-metric:$label"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
            color = usagePalette().muted,
        )
        Text(
            text = value,
            style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
        )
    }
}

@Composable
private fun ChatHeatmap(conversationsPerDay: Map<LocalDate, Int>, available: Boolean) {
    val today = LocalDate.now()
    val startSunday = today
        .with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        .minusWeeks(52)
    val numWeeks = 53
    val (q1, q2, q3) = heatmapQuartiles(conversationsPerDay.values)
    val cellSize = 11.dp
    val cellSpacing = 2.dp
    val monthLabelHeight = 14.dp
    val dowLabels = listOf(
        "",
        stringResource(R.string.stats_page_dow_mon),
        "",
        stringResource(R.string.stats_page_dow_wed),
        "",
        stringResource(R.string.stats_page_dow_fri),
        "",
    )
    val scrollState = rememberScrollState(initial = Int.MAX_VALUE)
    val colors = usagePalette()
    val unavailableDescription = stringResource(R.string.stats_page_heatmap_unavailable)

    Row(
        modifier = Modifier.testTag("usage-heatmap-grid").semantics {
            if (!available) stateDescription = unavailableDescription
        },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            modifier = Modifier.width(12.dp),
            verticalArrangement = Arrangement.spacedBy(cellSpacing),
        ) {
            Spacer(Modifier.height(monthLabelHeight + 2.dp))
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
            Row(horizontalArrangement = Arrangement.spacedBy(cellSpacing)) {
                for (weekIdx in 0 until numWeeks) {
                    val weekStart = startSunday.plusDays((weekIdx * 7).toLong())
                    val labelDate = (0..6)
                        .map { weekStart.plusDays(it.toLong()) }
                        .firstOrNull { it.dayOfMonth == 1 }
                    Box(
                        modifier = Modifier
                            .width(cellSize)
                            .height(monthLabelHeight),
                        contentAlignment = Alignment.BottomStart,
                    ) {
                        if (labelDate != null) {
                            Text(
                                text = if (labelDate.monthValue == 1) {
                                    labelDate.year.toString()
                                } else {
                                    labelDate.month.getDisplayName(JavaTextStyle.SHORT, LocalConfiguration.current.locales[0])
                                },
                                modifier = Modifier.wrapContentWidth(unbounded = true),
                                fontSize = 9.sp,
                                color = colors.muted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(cellSpacing)) {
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
                                modifier = Modifier.testTag("usage-heatmap-cell:$date"),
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
    modifier: Modifier = Modifier,
) {
    val colors = usagePalette()
    val color = when {
        unknown -> colors.heatmapEmpty
        alpha < 0f -> colors.bubble.copy(alpha = 0.3f)
        alpha == 0f -> colors.heatmapEmpty
        else -> colors.accent.copy(alpha = alpha)
    }
    Box(
        modifier = modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(color)
            .then(if (unknown) Modifier.border(0.5.dp, colors.line, RoundedCornerShape(2.dp)) else Modifier),
    )
}

@Composable
private fun UsageTokenRows(tokens: UsageTokenMetrics) {
    ModelMetricRow(stringResource(R.string.stats_page_token_total), formatStatsTokens(tokens.total))
    ModelMetricRow("输入（含缓存）", formatStatsTokens(tokens.input))
    ModelMetricRow(stringResource(R.string.stats_page_fresh_input_tokens), formatStatsTokens(tokens.freshInput))
    ModelMetricRow(stringResource(R.string.stats_page_output_tokens), formatStatsTokens(tokens.output))
    ModelMetricRow(stringResource(R.string.stats_page_cached_tokens), formatStatsTokens(tokens.reportedCached))
    ModelMetricRow(stringResource(R.string.stats_page_cache_creation_tokens), formatStatsTokens(tokens.reportedCreation))
}

@Composable
private fun StatsGrid(stats: UsageStatsSnapshot, modifier: Modifier = Modifier) {
    val tokens = stats.overviewTokens
    val currentTokens = stats.currentAccountingTokens
    fun scoped(current: Long?, lifetime: Long?): String = if (currentTokens == null) formatStatsTokens(lifetime)
        else formatCurrentLifetime(formatStatsTokens(current), formatStatsTokens(lifetime))
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            StatCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Forum,
                label = stringResource(R.string.stats_page_total_conversations),
                value = formatCurrentLifetime(
                    current = if (stats.currentDataAvailable) formatStatCount(stats.currentConversations.toLong()) else "0",
                    lifetime = if (stats.lifetimeAccountingAvailable) formatStatCount(stats.lifetimeConversations.toLong()) else "0",
                ),
            )
            StatCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.ChatBubbleOutline,
                label = stringResource(R.string.stats_page_total_messages),
                value = if (stats.messagesPending) "…" else formatCurrentLifetime(
                    current = if (stats.currentDataAvailable) formatStatCount(stats.currentMessages.toLong()) else "0",
                    lifetime = if (stats.lifetimeAccountingAvailable) formatStatCount(stats.lifetimeMessages.toLong()) else "0",
                ),
            )
        }
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Add,
            stringResource(R.string.stats_page_token_total), scoped(currentTokens?.total, tokens.total))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            StatCard(Modifier.weight(1f), Icons.Rounded.Keyboard, "输入（含缓存）", scoped(currentTokens?.input, tokens.input))
            StatCard(Modifier.weight(1f), Icons.AutoMirrored.Rounded.Notes,
                stringResource(R.string.stats_page_output_tokens), scoped(currentTokens?.output, tokens.output))
        }
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Keyboard,
            stringResource(R.string.stats_page_fresh_input_tokens), scoped(currentTokens?.freshInput, tokens.freshInput))
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Bolt,
            stringResource(R.string.stats_page_cached_tokens), scoped(currentTokens?.reportedCached, tokens.reportedCached))
        StatCard(Modifier.fillMaxWidth(), Icons.Rounded.Add,
            stringResource(R.string.stats_page_cache_creation_tokens), scoped(currentTokens?.reportedCreation, tokens.reportedCreation))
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
) {
    Card(modifier = modifier.testTag("usage-stat:$label")) {
        Column(
            modifier = Modifier.padding(7.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.material3.Icon(
                imageVector = icon,
                contentDescription = null,
                tint = usagePalette().toolbar,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = value,
                style = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
            )
            Text(
                text = label,
                style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
                color = usagePalette().muted,
            )
        }
    }
}
