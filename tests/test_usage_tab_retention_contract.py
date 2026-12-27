"""Tab-local rendering must not own the asynchronous model statistics projection."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCREEN = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/stats/UsageStatsScreen.kt'
STYLE = SCREEN.with_name('UsageStatsStyle.kt')


class UsageTabRetentionContractTest(unittest.TestCase):
    def test_model_projection_owner_is_independent_of_the_visible_tab(self):
        screen = SCREEN.read_text()
        owner = screen.split('val modelContent = ', 1)[1].split('SettingsScaffoldPage(', 1)[0]
        self.assertIn('if (!stats.isLoading && !loadFailed)', owner)
        self.assertIn('modelUsageContent(stats) else null', owner)
        self.assertNotIn('selectedTab', owner)
        self.assertIn('else if (selectedTab == UsageStatsTab.Models) {\n            modelContent?.invoke(this)', screen)
        model = screen.split('private fun modelUsageContent(', 1)[1].split('private fun ModelUsageGroupPart', 1)[0]
        for state in ('filterExpanded', 'expandedModels', 'startBound', 'endBound'):
            self.assertIn('var ' + state + ' by remember', model)
        self.assertIn('produceState<ModelReport?>(null,', model)
        self.assertIn('withContext(Dispatchers.Default)', model)
        self.assertIn('usage-model-loading', model)

    def test_tab_selection_does_not_reload_the_statistics_snapshot(self):
        screen = SCREEN.read_text()
        load = screen.split('LaunchedEffect(loadAttempt)', 1)[1].split('val modelContent = ', 1)[0]
        self.assertIn('channelFlow<UsageStatsSnapshot>', load)
        self.assertIn('.flowOn(Dispatchers.IO).collect { stats = it }', load)
        self.assertLess(load.index('load { preview -> trySend(preview) }'), load.index('send(complete)'))
        self.assertNotIn('selectedTab', load)
        self.assertIn('onSelect = { selectedTab = it }', screen)

    def test_page_publishes_ledger_before_bodies_and_skips_checkpoint_coverage(self):
        src = SCREEN.parents[3]
        route = (src / 'MainActivity.kt').read_text().split('"usage" -> UsageStatsScreen', 1)[1][:400]
        self.assertIn('retainedData.pageStats(publish)', route)
        self.assertIn('context.ensureActive()', route)
        data = (src / 'ui/RetainedConversationData.kt').read_text()
        page = data.split('fun pageStats(', 1)[1].split('private fun readStats', 1)[0]
        self.assertNotIn('RecordedUsageReader', page)
        self.assertIn('deferMessages = true', page)
        self.assertLess(page.index('publish(preview)'), page.index('messageVisibility.finish('))
        store = (src / 'storage/UsageStatisticsStore.kt').read_text()
        self.assertIn('if (deferMessages) 0 else messageCount(db)', store)
        self.assertIn('LEFT JOIN chat_row_revision', store)
        self.assertIn('if (stats.messagesPending) "…"', SCREEN.read_text())

    def test_pinned_slider_and_independent_scroll_positions(self):
        screen = SCREEN.read_text()
        header = screen.split('private fun UsageStatsTabs(', 1)[1].split('private fun Modifier.clickableNoRipple', 1)[0]
        self.assertIn('stickyHeader(key = "tabs")', screen)
        self.assertIn('if (selectedTab == UsageStatsTab.Models) modelsList else overviewList', screen)
        for state in ('overviewList', 'modelsList'):
            self.assertIn(f'val {state} = rememberLazyListState()', screen)
        for fragment in ('animateFloatAsState(', 'tween(230', '.fillMaxWidth(.5f)',
                         'translationX = direction * size.width * position', 'LayoutDirection.Rtl',
                         'if (dark) providerTabColors(false).color else Color(0xFFE8E8EF)',
                         'if (dark) providerTabColors(true).color else Color.White',
                         'colors.dark -> providerTabColors(selected).textColor',
                         'role = Role.Tab', 'selectableGroup()', 'Icons.Rounded.Forum', 'Icons.Rounded.ViewInAr'):
            self.assertIn(fragment, header)
        self.assertNotIn('.background(', header.split('private fun RowScope.UsageTabButton(', 1)[1])

    def test_filter_presets_and_custom_dates_use_the_original_bounds(self):
        screen = SCREEN.read_text()
        filters = screen.split('private fun ModelUsageFilterCard(', 1)[1].split('private val usageDateFormatter', 1)[0]
        for fragment in ('matchingUsageFilterPreset(', 'usageFilterPresetRange(preset, LocalDate.now())',
                         'UsageFilterPreset.entries).chunked(3)', 'if (preset == null) !filtered',
                         'onChange(UsageTimeBound(), UsageTimeBound(), null)', 'UsageDateRangePicker(',
                         'onChange(UsageTimeBound(from), UsageTimeBound(to), preferred)'):
            self.assertIn(fragment, filters)
        self.assertNotIn('providerTabColors', filters)

    def test_model_chart_and_subtotals_follow_the_filtered_projection(self):
        screen = SCREEN.read_text()
        projection = screen.split('value = withContext(Dispatchers.Default)', 1)[1].split('prepared', 1)[0]
        self.assertIn('usage.filtered(startBound.toMillis(endOfBound = false), endBound.toMillis(endOfBound = true))', projection)
        self.assertIn('ModelReport(filtered, stats.modelTokens(filtered))', projection)
        for fragment in ('filtered.models.map { if (it.totalAvailable) it.totalTokens else null }',
                         'values.none { it == null }', 'values.tokenSumAvailable',
                         'report.tokens.total?.takeIf { it > 0L } ?: return', 'filtered.shares(tokens.total)',
                         'ModelShareScrubber(report.segments, total)', 'modelTint(summary.firstModel + index)',
                         'formatStatsTokens(summary.total)', 'formatStatsTokens(model.totalTokens.takeIf { model.totalAvailable })',
                         'ModelShareBar(current)', 'itemsIndexed(provider.models'):
            self.assertIn(fragment, screen)

    def test_share_scrub_uses_drawn_segments_and_clears_immediately(self):
        chart = SCREEN.with_name('ModelShareScrubber.kt').read_text()
        for token in ('sum.toDouble() / total', 'if (count == 0L) continue', 'colors.modelTint(segment.index)',
                      'if (sum == total)', 'if (fraction < this[mid].end)', 'LayoutDirection.Rtl',
                      'detectDragGesturesAfterLongPress', 'onDragEnd = { selected = -1 }',
                      'onDragCancel = { selected = -1 }', 'finally { selected = -1 }',
                      'Text(part.provider', 'Text(part.model', 'formatTokenCount(part.amount)', 'part.amount.toDouble() / total'):
            self.assertIn(token, chart)

    def test_overview_and_model_cards_are_page_local_and_keep_dark_surfaces(self):
        ui = SCREEN.parents[2]
        presentation = (ui / 'components/UsagePresentation.kt').read_text()
        settings = presentation.split('internal fun Modifier.settingsOptionCardSurface(', 1)[1].split('\n@Composable', 1)[0]
        self.assertIn('Brush.linearGradient(usagePalette().sheet)', settings)
        self.assertIn('val card = Color(if (dark) 0xff24202f else 0xfffbf9ff)', presentation)
        surface = presentation.split('internal fun Modifier.usageCardSurface(', 1)[1].split('\n@Composable', 1)[0]
        for fragment in ('val radius = 22.dp', 'val top = if (first) radius else 0.dp',
                         'val bottom = if (last) radius else 0.dp', 'return clip(shape).background(usagePalette().card)'):
            self.assertIn(fragment, surface)
        self.assertNotIn('Brush.', surface)
        usage_card = presentation.split('internal fun UsageSurface(', 1)[1].split('\n@Composable', 1)[0]
        self.assertIn('.usageCardSurface()', usage_card)
        for name, args in (('SettingsHomeScreen.kt', 'first, last'), ('SettingsUiComponents.kt', '')):
            self.assertIn(f'.settingsOptionCardSurface({args})', (ui / 'screens/settings' / name).read_text())
        screen = SCREEN.read_text()
        style = STYLE.read_text()
        self.assertIn('StatsUsageSurface as Card', screen)
        self.assertIn('.statsSurface(first = first, last = last)', screen)
        self.assertIn('.statsSurface(total = total)', style)
        self.assertIn('if (LocalAppearanceDark.current) return usageCardSurface(first = first, last = last)', style)
        self.assertIn('clip(shape).background(Color.White).border(1.dp, edge, shape)', style)
        self.assertIn('Color(0xFFE5E4EC)', style)
        self.assertIn('Color(0xFFD8CEE6)', style)
        self.assertIn('settingsPageBackground()', screen)
        self.assertIn('if (colors.dark) colors.bubble else tone.fill', style)
        self.assertIn('if (colors.dark) colors.toolbar else tone.ink', style)
        for tone in ('Purple', 'Blue', 'Rose', 'Amber', 'Teal'):
            self.assertIn('StatsTone.' + tone, screen)
        for body in (settings, surface, usage_card):
            for override in ('.border(', '.drawBehind', '.shadow('):
                self.assertNotIn(override, body)


if __name__ == '__main__':
    unittest.main()
