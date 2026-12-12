"""Tab-local rendering must not own the asynchronous model statistics projection."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCREEN = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/stats/UsageStatsScreen.kt'


class UsageTabRetentionContractTest(unittest.TestCase):
    def test_model_projection_owner_is_independent_of_the_visible_tab(self):
        screen = SCREEN.read_text()
        owner = screen.split('val modelContent = ', 1)[1].split('SettingsScaffoldPage(', 1)[0]
        self.assertIn('if (!stats.isLoading && !loadFailed)', owner)
        self.assertIn('modelUsageContent(stats) else null', owner)
        self.assertNotIn('selectedTab', owner)
        self.assertIn('else if (selectedTab == UsageStatsTab.Models) {\n            modelContent?.invoke(this)', screen)
        model = screen.split('private fun modelUsageContent(', 1)[1].split('private fun ModelUsageGroupPart', 1)[0]
        for state in ('expandedModels', 'startBound', 'endBound'):
            self.assertIn('var ' + state + ' by remember', model)
        self.assertIn('produceState<Pair<ModelUsageSnapshot, UsageTokenMetrics>?>(null,', model)
        self.assertIn('withContext(Dispatchers.Default)', model)
        self.assertIn('usage-model-loading', model)

    def test_tab_selection_does_not_reload_the_statistics_snapshot(self):
        screen = SCREEN.read_text()
        load = screen.split('LaunchedEffect(loadAttempt)', 1)[1].split('val modelContent = ', 1)[0]
        self.assertIn('withContext(Dispatchers.IO)', load)
        self.assertIn('Result.success(load())', load)
        self.assertNotIn('selectedTab', load)
        self.assertIn('onSelect = { selectedTab = it }', screen)

    def test_top_tabs_share_provider_palette_without_recoloring_filter_presets(self):
        screen = SCREEN.read_text()
        tab = screen.split('private fun RowScope.UsageTabButton(', 1)[1].split('\n@Composable', 1)[0]
        for fragment in ('val buttonColors = providerTabColors(selected)', '.background(buttonColors.color)',
                         'color = buttonColors.textColor', 'role = Role.Tab'):
            self.assertIn(fragment, tab)
        filter_chip = screen.split('private fun UsageBoundChip(', 1)[1].split('private fun formatUsageDate', 1)[0]
        self.assertNotIn('providerTabColors', filter_chip)

    def test_overview_and_model_cards_share_the_borderless_settings_surface(self):
        ui = SCREEN.parents[2]
        presentation = (ui / 'components/UsagePresentation.kt').read_text()
        surface = presentation.split('internal fun Modifier.settingsOptionCardSurface(', 1)[1].split('\n@Composable', 1)[0]
        for fragment in ('val radius = 22.dp', 'val top = if (first) radius else 0.dp',
                         'val bottom = if (last) radius else 0.dp', 'val colors = usagePalette().sheet',
                         'if (first && last) Brush.linearGradient(colors) else Brush.horizontalGradient(colors)',
                         'return clip(shape).background(brush)'):
            self.assertIn(fragment, surface)
        usage_card = presentation.split('internal fun UsageSurface(', 1)[1].split('\n@Composable', 1)[0]
        self.assertIn('.settingsOptionCardSurface()', usage_card)
        for name in ('SettingsHomeScreen.kt', 'SettingsUiComponents.kt'):
            self.assertIn('.settingsOptionCardSurface()', (ui / 'screens/settings' / name).read_text())
        screen = SCREEN.read_text()
        self.assertIn('UsageSurface as Card', screen)
        group = screen.split('private fun ModelUsageGroupPart(', 1)[1].split('private enum class UsageBoundSide', 1)[0]
        self.assertIn('.settingsOptionCardSurface(first = first, last = last)', group)
        self.assertIn('itemsIndexed(provider.models', screen)
        for body in (surface, usage_card, group):
            for override in ('.border(', '.drawBehind', '.shadow('):
                self.assertNotIn(override, body)


if __name__ == '__main__':
    unittest.main()
