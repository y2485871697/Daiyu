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
        self.assertEqual(45, len(keys))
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
        examples = (UI / 'ProviderExamples.kt').read_text()
        self.assertEqual({t[0] for t in self.brands}, set(re.findall(r'"([a-z0-9]+)" to ProviderModelCaption', examples)))
        self.assertIn('val apiId: String = name', source)
        self.assertIn('infer(it.apiId, it.name)', source)
        self.assertIn('models.all { (id, label) -> infer(id, label) == brand }', source)
        self.assertIn('ProviderHero(brand, current?.name.orEmpty(), card?.current)', page)
        self.assertNotIn('providerCardExamples', page)
        self.assertIn('ProviderGroupItem(first = index == 0, last = index == rows.lastIndex)', page)
        self.assertIn('colors = providerSwitchColors()', page)
        self.assertIn('disabledCheckedTrackColor = active', (UI / 'ProviderControls.kt').read_text())

    def test_provider_switch_only_mutates_conversation_after_confirmation(self):
        local = (UI / 'LocalCatalogModelsScreen.kt').read_text()
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        self.assertIn('actions.choose != null && selectionCurrent()', local)
        self.assertIn('model.id == actions.currentModelId ->', local)
        self.assertIn('if (actions.choose == null) {', local)
        self.assertIn('else -> choosing = ticket.copy()', local)
        confirmation = local.split('choosing?.let { selection ->', 1)[1].split('val addVisit', 1)[0]
        self.assertIn('DaiyuConfirmDialog("切换当前模型？"', confirmation)
        self.assertLess(confirmation.index('!matches(selection)'), confirmation.index('choose(selection,'))
        action = route.split('choose = { selection,', 1)[1].split('rename = {', 1)[0]
        self.assertIn('controller.taskConfigurationBusy(conversationId)', action)
        self.assertIn('controller.selectActiveProviderCatalogModel(', action)
        self.assertIn('conversation = conversationId', action)
        self.assertIn('if (success) d.boundModelId = selection.record.id', action)
        self.assertNotIn('repo.activate(', action)

    def test_transition_to_models_is_gated_by_readback(self):
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        block = route.split('result.fold(onSuccess = { loaded ->', 1)[1].split('}, onFailure', 1)[0]
        self.assertLess(block.index('savedPageUi.configurationSaveCommitted && (registered || savedPageUi.manageAfterSave)'),
                        block.index('savedPageUi.modelTab.value = true'))
        self.assertIn('beforeModels = if (dirty) ({ requestSave(draft, true) }) else null', route)
        self.assertIn('放弃未保存的配置？', route)
        self.assertIn('provider.enabled && currentProviderSlotId == provider.slotId', route)
