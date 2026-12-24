"""Verify the Android resource set and template defaults without hitting any provider."""
from pathlib import Path
from urllib.parse import urlsplit
import re
import unittest

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
UI = MAIN / 'kotlin/app/daiyu/android/ui/screens/settings'


class ProviderBrandCardsTest(unittest.TestCase):
    source = (UI / 'ProviderTemplates.kt').read_text()
    brands = re.findall(r'ProviderTemplate\("(\w+)", "([^"]+)", "([^"]+)", "([^"]*)",\s*"([^"]*)", ProviderProtocol\.(\w+)', source)

    def test_complete_unique_resources(self):
        keys = {entry[0] for entry in self.brands}
        self.assertEqual(46, len(keys))
        self.assertIn('popularProviders = listOf("st", "deepseek"', self.source)
        self.assertEqual(len(keys), len(self.brands))
        self.assertEqual({'国内', '海外', '聚合', '本地'}, {entry[2] for entry in self.brands})
        for kind in ('mark', 'card_day', 'card_night'):
            seen = set()
            for key in keys:
                name = f'dy_{kind}_{key}'
                self.assertIn('R.drawable.' + name + ',', self.source)
                data = (MAIN / 'res/drawable-nodpi' / (name + '.webp')).read_bytes()
                self.assertEqual(data[:4] + data[8:12], b'RIFFWEBP')
                self.assertEqual(int.from_bytes(data[4:8], 'little') + 8, len(data))
                seen.add(data)
            self.assertEqual(len(keys), len(seen))

    def test_defaults_are_not_credentials_and_local_http_stays_local(self):
        protocols = {}
        for key, _, section, _, address, protocol in self.brands:
            protocols[key] = protocol
            if not address:
                continue
            url = urlsplit(address)
            self.assertTrue(url.hostname)
            self.assertFalse(url.username or url.password or url.query or url.fragment)
            if section == '本地':
                self.assertEqual('localhost', url.hostname)
            else:
                self.assertEqual('https', url.scheme)
        self.assertEqual('GEMINI', protocols['gemini'])
        self.assertEqual('MESSAGES', protocols['claude'])
        self.assertEqual('RESPONSES', protocols['openai'])

    def test_card_preview_has_no_model_mutation_or_network(self):
        cards = (UI / 'ProviderBrandCards.kt').read_text()
        self.assertIn('showCloseButton = false', cards)
        self.assertIn('if (dark) brand.dark else brand.light', cards)
        for word in ('apiKey', 'WebView', 'registerProvider(', 'selectConversationModel(', '切换模型'):
            self.assertNotIn(word, cards)
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        template = route.split('onTemplate = { template ->', 1)[1].split('onManage =', 1)[0]
        self.assertIn('NewProviderDraft(template.protocol)', template)
        self.assertIn('draft.copy(providerName = template.name, endpoint = template.endpoint)', template)
        self.assertNotIn('controller.', template)

    def test_custom_provider_uses_real_model_id_before_display_label_and_no_fake_gallery_values(self):
        page = (UI / 'ProviderDirectoryPage.kt').read_text()
        source = (UI / 'ProviderBrandCards.kt').read_text()
        self.assertIn('val apiId: String = name', source)
        self.assertIn('infer(it.apiId, it.name)', source)
        self.assertIn('models.all { (id, label) -> infer(id, label) == brand }', source)
        self.assertIn('ProviderHero(brand, current?.name.orEmpty(), card?.current)', page)
        self.assertNotIn('providerCardExamples', page)
        self.assertIn('ProviderGroupItem(first = index == 0, last = index == rows.lastIndex, modifier = measureRow)', page)
        self.assertIn('if (timing == null || !timing.recordingPageFrames()) Modifier else Modifier.layout', page)
        measure = page.split('val measureRow =', 1)[1].split('val filter = directory.filter', 1)[0]
        self.assertEqual(1, measure.count('child.measure(constraints)'))
        self.assertIn('layout(row.width, row.height) { row.placeRelative(0, 0) }', measure)
        for stage in ('HERO', 'SEARCH', 'FILTER', 'ROW', 'MEASURE'):
            self.assertIn(f'begin(NavigationStage.PROVIDER_{stage})', page)
        self.assertNotIn('providerCardExamples', source)
        self.assertNotIn('provider-gallery', page)
        self.assertIn('size(48.dp).testTag("provider-library-add")', page)
        self.assertIn('size(38.dp).background(settingsCardColor(), CircleShape)', page)

    def test_provider_switches_share_the_parent_settings_colors(self):
        self.assertIn('SettingsSwitchRow("启用提供商"', (UI / 'ModelSettingsScreen.kt').read_text())
        for name in ('ProviderDirectoryPage.kt', 'SettingsUiComponents.kt'):
            self.assertIn('colors = settingsRowSwitchColors()', (UI / name).read_text())
        theme = (UI / 'ProviderSettingsTheme.kt').read_text()
        self.assertLess(theme.index('val switches = settingsRowSwitchColors()'), theme.index('MiuixTheme(colors = colors)'))
        self.assertIn('LocalSettingsSwitchColors provides switches', theme)
        self.assertNotIn('providerSwitchColors', (UI / 'ProviderControls.kt').read_text())

    def test_provider_row_and_settings_button_edit_without_switching_conversations(self):
        local = (UI / 'LocalCatalogModelsScreen.kt').read_text()
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        self.assertIn('providerLayout = true', route)
        self.assertIn('else if (actions.providerLayout) openEditor()', local)
        self.assertIn('.clickable(enabled = editorEnabled) { openEditor() }', local)
        self.assertIn('ticket != null && matches(ticket)', local.split('fun openEditor() {', 1)[1].split('ProviderGroupItem(', 1)[0])
        self.assertIn('if (selection != null) changeSelection(', local)
        self.assertIn('selectedIds = setOf(model.id)', local)
        for old in ('切换当前模型？', 'actions.choose', 'model-hint', '点按名称可切换模型'):
            self.assertNotIn(old, local)
        self.assertNotIn('controller.selectActiveProviderCatalogModel(', route)
        self.assertNotIn('repo.activate(', route)

    def test_transition_to_models_is_gated_by_readback(self):
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        block = route.split('result.fold(onSuccess = { loaded ->', 1)[1].split('}, onFailure', 1)[0]
        self.assertLess(block.index('savedPageUi.configurationSaveCommitted && (registered || savedPageUi.manageAfterSave)'),
                        block.index('savedPageUi.modelTab.value = true'))
        self.assertIn('beforeModels = if (dirty) ({ requestSave(draft, true) }) else null', route)
        self.assertIn('放弃未保存的配置？', route)
        self.assertIn('provider.enabled && currentProviderSlotId == provider.slotId', route)
