"""Source-order guards only; Android rendering remains part of the UI batch."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings'
SEARCH = 'ProviderSearch(query, { query = it }, "搜索模型名称或 ID", "local-model-search")'


class ProviderModelSearchLayoutContractTest(unittest.TestCase):
    def test_catalog_search_heads_the_model_list_before_its_title(self):
        source = (UI / 'LocalCatalogModelsScreen.kt').read_text()
        layout = source.split('        headerContent()', 1)[1]
        title = 'SettingsSectionTitle(if (loaded && !catalog.failed) "模型数量 · $count" else "模型列表")'
        self.assertEqual(1, layout.count(SEARCH))
        self.assertLess(layout.index('ProviderModelManagementCard('), layout.index(title))
        self.assertLess(layout.index(SEARCH), layout.index(title))
        self.assertLess(layout.index(SEARCH), layout.index('if (loaded && !catalog.failed && snapshot?.models.isNullOrEmpty())'))
        self.assertLess(layout.index(SEARCH), layout.index('item("local-model:${model.id}")'))
        self.assertIn('query.isBlank() || it.id.contains(query.trim(), true) || it.displayName.contains(query.trim(), true)', layout)

    def test_unsaved_provider_returns_to_configuration_instead_of_dead_actions(self):
        source = (UI / 'ProviderModelsComponents.kt').read_text()
        layout = source.split('internal fun ProviderEmptyModelsPage(', 1)[1]
        self.assertNotIn('ProviderModelManagementCard(', layout)
        self.assertNotIn('local-model-search', layout)
        self.assertIn('ProviderActionButton("返回配置", onConfigure', layout)
        self.assertIn('listState = listState', layout)


if __name__ == '__main__':
    unittest.main()
