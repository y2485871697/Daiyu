"""Source-order guards only; Android rendering remains part of the UI batch."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings'
SEARCH = 'ProviderSearch(query, { query = it }, "搜索模型名称或 ID", "local-model-search")'


class ProviderModelSearchLayoutContractTest(unittest.TestCase):
    def test_catalog_search_heads_provider_rows_without_a_duplicate_section_title(self):
        source = (UI / 'LocalCatalogModelsScreen.kt').read_text()
        layout = source.split('if (selectionBar == null) headerContent()', 1)[1]
        self.assertEqual(1, layout.count(SEARCH))
        self.assertLess(layout.index('ProviderModelManagementCard('), layout.index(SEARCH))
        self.assertLess(layout.index(SEARCH), layout.index('if (loaded && !catalog.failed && snapshot?.models.isNullOrEmpty())'))
        self.assertLess(layout.index(SEARCH), layout.index('item("local-model:${model.id}")'))
        self.assertLess(layout.index('if (!provider) {'), layout.index('SettingsSectionTitle('))
        self.assertIn('val filter = query.trim()', source)
        self.assertIn('filter.isEmpty() || it.id.contains(filter, true) || it.displayName.contains(filter, true)', source)
        self.assertIn('filtering = true) { query = "" }', layout)
        self.assertIn('if (caption != model.id) Text(model.id', layout)
        self.assertIn('if (context != null) Text(modelContextWindowLabel(context)', layout)
        self.assertIn('ModelBrandIcon(model.id, Modifier.size(22.dp).testTag("local-model-brand:${model.id}")', layout)
        self.assertIn('displayName = model.displayName, tint = tint, providerName = providerName', layout)
        row = layout.split('item("local-model:${model.id}")', 1)[1]
        self.assertLess(row.index('ModelBrandIcon(model.id,'), row.index('if (!actions.providerLayout)'))
        self.assertNotIn('if (image) DaiyuIcons.Image else DaiyuIcons.Model', layout)

    def test_provider_add_and_fetch_share_one_card_and_management_moves_to_toolbar(self):
        source = (UI / 'LocalCatalogModelsScreen.kt').read_text()
        controls = (UI / 'ProviderModelsComponents.kt').read_text()
        card = controls.split('internal fun ProviderModelManagementCard(', 1)[1].split('@Composable', 1)[0]
        self.assertEqual(2, card.count('ModelManagementAction('))
        self.assertIn('RoundedCornerShape(22.dp)).background(settingsCardColor())', card)
        self.assertLess(card.index('"model-catalog-fetch"'), card.index('Spacer('))
        self.assertLess(card.index('Spacer('), card.index('"local-model-add"'))
        self.assertIn('if (provider && actions.deleteSelected != null && selection == null)', source)
        self.assertIn('alternateTopBar = selectionBar', source)
        self.assertIn('CatalogSelectionBar(selection.size', source)
        self.assertIn('CatalogSelectionAction("反选"', source)
        self.assertIn('CatalogSelectionAction("删除"', source)
        self.assertIn('DaiyuIcons.Close', controls)
        self.assertIn('if (allSelected) "全不选" else "全选"', controls)

    def test_unsaved_provider_returns_to_configuration_instead_of_dead_actions(self):
        source = (UI / 'ProviderModelsComponents.kt').read_text()
        layout = source.split('internal fun ProviderEmptyModelsPage(', 1)[1]
        self.assertNotIn('ProviderModelManagementCard(', layout)
        self.assertNotIn('local-model-search', layout)
        self.assertIn('ProviderActionButton("返回配置", onConfigure', layout)
        self.assertIn('listState = listState', layout)


if __name__ == '__main__':
    unittest.main()
